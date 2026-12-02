package com.folio.launcher.car

import android.annotation.SuppressLint
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.Context
import android.content.Intent
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.net.toUri
import com.folio.launcher.FolioApp
import com.folio.launcher.data.CarCall
import com.folio.launcher.data.OpenCodeApp
import com.folio.launcher.data.PrefsStore
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * "Call OpenCode" (brief aa-2): Opagent hosts the OpenCode app's own Start-call widget, hidden, and
 * presses it. It is the one widget host in Opagent and it draws nothing on the home screen.
 *
 * Why this works with public APIs only (quoted in the PR): a hosted widget's RemoteViews carry the
 * provider's own click PendingIntent, and the platform sends it with
 * `ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED` on the click, so the host lends its own
 * background-start privilege — Opagent's `SYSTEM_ALERT_WINDOW` grant (Settings › Appear on top). The
 * OpenCode side has no assistant check on that path; it starts its private router itself.
 *
 * The pieces:
 * - [provider] finds OpenCode's Start-call provider (by its class name, and nothing else) among the
 *   installed OpenCode builds. Nothing is listed, allocated or bound until Settings › Car asks.
 * - [allocate], [bind], [bindIntent], [known] and [forget] are the setup: a widget id of Opagent's own
 *   host, bound to that provider (the consent screen when the platform wants one), released on Forget.
 * - [press] makes a host view for the stored id, waits up to [WAIT_MS] for its RemoteViews, clicks
 *   its one call button, and stops listening again. The host listens only while that happens.
 * - [attempt] is what both callers run: one attempt process-wide ([busy]), press, else ask OpenCode
 *   to open its last session, then record the result in Prefs — unless [cancelAttempts] (Off,
 *   Forget, safe mode) ran while it was waiting.
 *
 * Opagent cannot see the call start, and a blocked background launch or a cancelled PendingIntent is
 * swallowed by the platform, so a press is reported as "asked", never as "started".
 *
 * Everything touching an [AppWidgetHost] or a view runs on the main thread; nothing here is ever
 * listening, holding a view or holding a binding the owner didn't set up.
 */
@SuppressLint("StaticFieldLeak")
object CallButton {
    /** Opagent's one host id. Stable across restarts, so a stored widget id keeps its binding. */
    const val HOST_ID = 0x0FA110

    /** How long a press waits for the widget's RemoteViews: the car's tap can't hang. */
    const val WAIT_MS = 2_000L

    /** How often that wait looks for the views. */
    private const val POLL_MS = 50L

    /** The provider's class name, as OpenCode's manifest declares it; nothing else is accepted. */
    private const val START_CALL_CLASS = "StartCallWidgetReceiver"

    /**
     * Main thread only: built on the first press, kept so a stored widget id stays valid. Both this
     * and [view] are made with the application context, so neither holds an activity or a window —
     * they are the one process-wide host, the way any launcher keeps its own.
     */
    @SuppressLint("StaticFieldLeak")
    private var host: AppWidgetHost? = null

    /** The one host view, made on the first press and reused: it is never attached to a window. */
    @SuppressLint("StaticFieldLeak")
    private var view: AppWidgetHostView? = null

    /** The widget id [view] was made for. */
    private var viewId: Int = 0

    /** One attempt process-wide: a second tap (Settings or the car) does nothing (note 3). */
    private val busy = AtomicBoolean(false)

    /**
     * Bumped by [cancelAttempts]: Off, Forget and a bare-mode start make an attempt already waiting
     * press nothing, launch nothing and write nothing (note 4).
     */
    @Volatile
    private var token = 0L

    /** Whether an attempt may still act: nothing cancelled it, and Opagent is in normal mode. */
    fun alive(mine: Long, context: Context): Boolean =
        mine == token && (context.applicationContext as? FolioApp)?.safeMode != true

    /** Off, Forget or a bare-mode start: every attempt already under way stops where it is. */
    fun cancelAttempts() {
        // Only the flag: a running attempt releases [busy] in its own finally, so cancelling can
        // never let a second attempt run beside one that is still waiting.
        token++
    }

    /** The attempt token to carry through one attempt. */
    fun token(): Long = token

    /** The OpenCode package that answers: release first, then the dev build. */
    fun packageName(context: Context): String? = OpenCodeApp.installed(context.packageManager)

    /**
     * OpenCode's Start-call provider, or null when the app isn't installed or its build has no such
     * widget. The class name decides and nothing else: another widget of the same app is never
     * pressed (note 7), so a rename shows as "call button wasn't found: update Opagent".
     */
    fun provider(context: Context): AppWidgetProviderInfo? {
        val manager = AppWidgetManager.getInstance(context) ?: return null
        val user = Process.myUserHandle()
        for (pkg in OpenCodeApp.PACKAGES) {
            val providers = runCatching { manager.getInstalledProvidersForPackage(pkg, user) }
                .getOrNull()
                .orEmpty()
            providers.firstOrNull { it.provider.className.endsWith(START_CALL_CLASS) }
                ?.let { return it }
        }
        return null
    }

    /** What the Settings row and the car row are told: what is there, held and allowed. */
    fun setup(context: Context, widgetId: Int): CallSetup = CallSetup(
        installed = packageName(context) != null,
        provider = provider(context) != null,
        held = held(context, widgetId),
        overlay = overlay(context),
    )

    /** The widget service's own record of [widgetId], or null when it no longer knows the id (note 8). */
    fun info(context: Context, widgetId: Int): AppWidgetProviderInfo? {
        if (widgetId <= 0) return null
        val manager = AppWidgetManager.getInstance(context) ?: return null
        return runCatching { manager.getAppWidgetInfo(widgetId) }.getOrNull()
    }

    /** True when [widgetId] is bound to OpenCode's Start-call provider right now. */
    fun held(context: Context, widgetId: Int): Boolean =
        info(context, widgetId)?.let { isStartCall(it) } == true

    /** Whether [info] is OpenCode's own Start-call widget and nothing else (notes 7 and 9 of aa-2). */
    private fun isStartCall(info: AppWidgetProviderInfo): Boolean {
        val provider = info.provider ?: return false
        return provider.packageName in OpenCodeApp.PACKAGES &&
            provider.className.endsWith(START_CALL_CLASS)
    }

    /** Whether Opagent may draw over other apps: the one background-start exemption a press needs. */
    fun overlay(context: Context): Boolean =
        runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)

    /** The system page that grants it, for Opagent itself. */
    fun overlayIntent(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:${context.packageName}".toUri())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** A fresh widget id of Opagent's own host. Main thread only. */
    fun allocate(context: Context): Int = host(context).allocateAppWidgetId()

    /** Binds [widgetId] to [info] straight away; false means the platform wants its consent screen. */
    fun bind(context: Context, widgetId: Int, info: AppWidgetProviderInfo): Boolean =
        runCatching {
            AppWidgetManager.getInstance(context).bindAppWidgetIdIfAllowed(widgetId, info.provider)
        }.getOrDefault(false)

    /**
     * The consent screen, as AppWidgetManager documents it: "if this method returns false, call
     * ACTION_APPWIDGET_BIND to request permission to bind", carrying the id and the provider.
     */
    fun bindIntent(widgetId: Int, info: AppWidgetProviderInfo): Intent =
        Intent(AppWidgetManager.ACTION_APPWIDGET_BIND)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER, info.provider)

    /** Forget: the binding and the view go with the id, and any attempt under way is cancelled. */
    fun forget(context: Context, widgetId: Int) {
        cancelAttempts()
        if (widgetId <= 0) return
        if (viewId == widgetId) {
            view = null
            viewId = 0
        }
        runCatching { host(context).deleteAppWidgetId(widgetId) }
    }

    /**
     * The one press path: press [widgetId]'s button, and — whenever the click did not go out — ask
     * OpenCode to open its last session instead. Records the result unless [cancelAttempts] ran.
     * Returns null when it was cancelled, so the caller announces nothing.
     *
     * [mine] is the [token] the caller read before its own first suspension (the car reads Prefs
     * before calling this), so an Off, a Forget or a bare-mode start landing during that read still
     * stops the attempt (note 4). Left out, it is read here, before this function's first suspension.
     */
    suspend fun attempt(
        context: Context,
        store: PrefsStore,
        widgetId: Int,
        mine: Long = token(),
    ): CarCall? {
        if (!busy.compareAndSet(false, true)) {
            // One attempt at a time: the second tap presses nothing (note 3) — and says so only
            // when nothing cancelled it meanwhile.
            val record = CallPlan.record(CallPress.Busy, null, System.currentTimeMillis())
            if (alive(token(), context)) runCatching { store.update { it.copy(carCall = record) } }
            return record
        }
        try {
            if (!alive(mine, context)) return null
            val press = press(context, widgetId, mine)
            if (press == null) return null
            // A click that went out is the end of it: a second launch could land on a starting call.
            val fallback = if (press is CallPress.Pressed) {
                null
            } else {
                if (!alive(mine, context)) return null
                openLastSession(context)
            }
            if (!alive(mine, context)) return null
            val record = CallPlan.record(press, fallback, System.currentTimeMillis())
            runCatching { store.update { it.copy(carCall = record) } }
            return record
        } finally {
            busy.set(false)
        }
    }

    /**
     * Make the host view for [widgetId], wait up to [WAIT_MS] for its RemoteViews, click its one
     * call button. Null means [cancelAttempts] ran while it waited (note 4); nothing was clicked.
     */
    suspend fun press(context: Context, widgetId: Int, mine: Long): CallPress? {
        if (widgetId <= 0) return CallPress.NotSetUp
        val info = info(context, widgetId) ?: return CallPress.NotSetUp
        // The same provider check [held] makes (note 7): another widget of the same package, or one
        // whose class OpenCode renamed, is never hosted or clicked — the row's own status then says
        // "OpenCode's call button wasn't found: update Opagent".
        if (!isStartCall(info)) return CallPress.NotSetUp
        return withContext(Dispatchers.Main) {
            val appWidgetHost = host(context)
            try {
                // The view first, then listening: the platform hands a starting host the views it
                // already has, and they can only land in a view that exists.
                val hosted = view(context, appWidgetHost, widgetId, info)
                appWidgetHost.startListening()
                val button = when (val target = awaitButton(hosted, WAIT_MS)) {
                    Target.None -> return@withContext CallPress.DidntLoad
                    Target.Unclear -> return@withContext CallPress.Ambiguous
                    is Target.One -> target.view
                }
                if (!alive(mine, context)) return@withContext null
                if (!button.performClick()) return@withContext CallPress.Ambiguous
                CallPress.Pressed
            } catch (e: Exception) {
                CallPress.Failed(e.javaClass.simpleName)
            } finally {
                // The host listens only while a press is in progress (brief aa-2).
                runCatching { appWidgetHost.stopListening() }
            }
        }
    }

    /**
     * Ask OpenCode to open its last session, the one tap left after a press Opagent couldn't make: the
     * app's own `opencode://last-session`, else its launcher entry. The result says exactly which
     * was asked, and whether "Appear on top" was there to let a background start through (note 9).
     */
    fun openLastSession(context: Context): CallFallback {
        val pkg = packageName(context) ?: return CallFallback.NotInstalled
        val granted = overlay(context)
        var lastSession = true
        val sent = runCatching {
            val intent = Intent(Intent.ACTION_VIEW, "opencode://last-session".toUri())
                .setPackage(pkg)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val launch = if (context.packageManager.resolveActivity(intent, 0) != null) {
                intent
            } else {
                lastSession = false
                context.packageManager.getLaunchIntentForPackage(pkg)
            }
            if (launch == null) {
                false
            } else {
                context.startActivity(launch)
                true
            }
        }.getOrDefault(false)
        return when {
            !sent -> CallFallback.Failed
            lastSession && granted -> CallFallback.LastSession
            lastSession -> CallFallback.MaybeBlockedLast
            granted -> CallFallback.App
            else -> CallFallback.MaybeBlockedApp
        }
    }

    /** Opagent's one host: made on first use, never listening outside [press]. Main thread only. */
    private fun host(context: Context): AppWidgetHost =
        host ?: AppWidgetHost(context.applicationContext, HOST_ID).also { host = it }

    /**
     * The one host view for [widgetId], made on the first press and kept: a view for another id is
     * dropped (its id was forgotten, which took the view with it).
     */
    private fun view(
        context: Context,
        appWidgetHost: AppWidgetHost,
        widgetId: Int,
        info: AppWidgetProviderInfo,
    ): AppWidgetHostView {
        view?.let { if (viewId == widgetId) return it }
        return appWidgetHost.createView(context, widgetId, info).also {
            view = it
            viewId = widgetId
        }
    }

    /** What a wait for the widget's views found. */
    private sealed interface Target {
        /** The one call button. */
        data class One(val view: View) : Target

        /** No clickable view in the widget, or the views never arrived. */
        data object None : Target

        /** Several clickables and no single one saying "call": nothing may be clicked. */
        data object Unclear : Target
    }

    /**
     * Up to [waitMs] for the widget's RemoteViews, then its one call button: the only clickable view,
     * or the only one of several whose text or content description says "call". Two candidates and
     * no telling which is the call row is [Target.Unclear] — the caller reports "looks different"
     * and clicks nothing (note 7).
     */
    private suspend fun awaitButton(root: View, waitMs: Long): Target {
        val until = SystemClock.uptimeMillis() + waitMs
        while (true) {
            val found = clickables(root)
            when {
                found.size == 1 -> return Target.One(found.first())
                found.size > 1 -> {
                    val named = found.filter { describesCall(it) }
                    return if (named.size == 1) Target.One(named.first()) else Target.Unclear
                }
            }
            if (SystemClock.uptimeMillis() >= until) return Target.None
            delay(POLL_MS)
        }
    }

    /** Every clickable view under [root]: a RemoteViews click is an `OnClickListener`. */
    private fun clickables(root: View): List<View> {
        val found = ArrayList<View>(4)
        fun walk(view: View) {
            if (view !== root && (view.hasOnClickListeners() || view.isClickable)) found += view
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) walk(view.getChildAt(index))
            }
        }
        walk(root)
        return found
    }

    /** Whether a view's own words say "call" (the widget's row is labelled "Start Call"). */
    private fun describesCall(view: View): Boolean {
        val description = view.contentDescription?.toString().orEmpty()
        val text = (view as? TextView)?.text?.toString().orEmpty()
        return description.contains("call", ignoreCase = true) || text.contains("call", ignoreCase = true)
    }
}
