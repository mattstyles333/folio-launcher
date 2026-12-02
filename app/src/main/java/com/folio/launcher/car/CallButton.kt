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
import com.folio.launcher.data.CarCall
import com.folio.launcher.data.OpenCodeApp
import com.folio.launcher.data.PrefsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * "Call OpenCode" (brief aa-2): Folio hosts the OpenCode app's own Start-call widget, hidden, and
 * presses it. It is the one widget host in Folio and it draws nothing on the home screen.
 *
 * Why this works with public APIs only (quoted in the PR): a hosted widget's RemoteViews carry the
 * provider's own click PendingIntent, and the platform sends it with
 * `ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED` on the click, so the host lends its own
 * background-start privilege — Folio's `SYSTEM_ALERT_WINDOW` grant (Settings › Appear on top). The
 * OpenCode side has no assistant check on that path; it starts its private router itself.
 *
 * The pieces:
 * - [provider] finds OpenCode's Start-call provider among the installed OpenCode builds. Nothing is
 *   listed, allocated or bound until Settings › Car asks.
 * - [allocate], [bind], [bindIntent] and [forget] are the setup: a widget id of Folio's own host,
 *   bound to that provider (the consent screen when the platform wants one), and released on Forget.
 * - [press] makes a host view for the stored id, waits up to [WAIT_MS] for its RemoteViews, clicks
 *   its one clickable view, and lets the view go again. The host listens only while that happens.
 * - [attempt] is what both callers run: press, else open OpenCode on the last session, then record
 *   the result in Prefs. Folio cannot see whether the call started; the row says so.
 *
 * Everything touching an [AppWidgetHost] or a view runs on the main thread; nothing here is ever
 * listening, holding a view or holding a binding the owner didn't set up.
 */
@SuppressLint("StaticFieldLeak")
object CallButton {
    /** Folio's one host id. Stable across restarts, so a stored widget id keeps its binding. */
    const val HOST_ID = 0x0FA110

    /** How long a press waits for the widget's RemoteViews: the car's tap can't hang. */
    const val WAIT_MS = 2_000L

    /** How often that wait looks for the views. */
    private const val POLL_MS = 50L

    /** The provider's class name, as OpenCode's manifest declares it; used to pick it out of a package. */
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

    /** The OpenCode package that answers: release first, then the dev build. */
    fun packageName(context: Context): String? = OpenCodeApp.installed(context.packageManager)

    /**
     * OpenCode's Start-call provider, or null when the app isn't installed or its build has no such
     * widget. Matched by the receiver's class name first (the widget exists in both builds under the
     * same class), then by a provider label that says "call".
     */
    fun provider(context: Context): AppWidgetProviderInfo? {
        val manager = AppWidgetManager.getInstance(context) ?: return null
        val user = Process.myUserHandle()
        for (pkg in OpenCodeApp.PACKAGES) {
            val providers = runCatching { manager.getInstalledProvidersForPackage(pkg, user) }
                .getOrNull()
                .orEmpty()
            providers.firstOrNull { it.provider.className.contains(START_CALL_CLASS, ignoreCase = true) }
                ?.let { return it }
            providers.firstOrNull {
                it.loadLabel(context.packageManager).contains("call", ignoreCase = true)
            }?.let { return it }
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

    /** True when [widgetId] is bound to one of OpenCode's providers right now. */
    fun held(context: Context, widgetId: Int): Boolean {
        if (widgetId <= 0) return false
        val manager = AppWidgetManager.getInstance(context) ?: return false
        val info = runCatching { manager.getAppWidgetInfo(widgetId) }.getOrNull() ?: return false
        return info.provider?.packageName?.let { it in OpenCodeApp.PACKAGES } == true
    }

    /** Whether Folio may draw over other apps: the one background-start exemption a press needs. */
    fun overlay(context: Context): Boolean =
        runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)

    /** The system page that grants it, for Folio itself. */
    fun overlayIntent(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:${context.packageName}".toUri())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** A fresh widget id of Folio's own host: the caller stores it before binding. Main thread only. */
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

    /** Forget: the binding and the view go with the id. Main thread only. */
    fun forget(context: Context, widgetId: Int) {
        if (widgetId <= 0) return
        if (viewId == widgetId) {
            view = null
            viewId = 0
        }
        runCatching { host(context).deleteAppWidgetId(widgetId) }
    }

    /**
     * The one press path: make a host view for [widgetId], click its button, and — whenever that
     * isn't a press — open OpenCode on the last session instead, saying which of the two was tried.
     */
    suspend fun attempt(
        context: Context,
        store: PrefsStore,
        widgetId: Int,
    ): CarCall {
        val press = press(context, widgetId)
        val fallback = if (press is CallPress.Pressed) null else openLastSession(context)
        val record = CallPlan.record(press, fallback, System.currentTimeMillis())
        runCatching { store.update { it.copy(carCall = record) } }
        return record
    }

    /**
     * Make the host view for [widgetId], wait up to [WAIT_MS] for its RemoteViews, click the one
     * clickable view, and let both go. The host listens only for the length of this call.
     */
    suspend fun press(context: Context, widgetId: Int): CallPress {
        if (widgetId <= 0) return CallPress.NotSetUp
        val manager = AppWidgetManager.getInstance(context) ?: return CallPress.NotSetUp
        val info = runCatching { manager.getAppWidgetInfo(widgetId) }.getOrNull()
            ?: return CallPress.NotSetUp
        return withContext(Dispatchers.Main) {
            val appWidgetHost = host(context)
            try {
                // The view first, then listening: the platform hands a starting host the views it
                // already has, and they can only land in a view that exists.
                val hosted = view(context, appWidgetHost, widgetId, info)
                appWidgetHost.startListening()
                val button = awaitButton(hosted, WAIT_MS) ?: return@withContext CallPress.DidntLoad
                if (!button.performClick()) return@withContext CallPress.DidntLoad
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
     * OpenCode on the last session, the one tap left after a press Folio couldn't make: the app's own
     * `opencode://last-session`, else its launcher entry. With "Appear on top" off this is a start
     * from the background, which the platform may drop without saying so — hence [MaybeBlocked].
     */
    fun openLastSession(context: Context): CallFallback {
        val pkg = packageName(context) ?: return CallFallback.NotInstalled
        val overlayGranted = overlay(context)
        val sent = runCatching {
            val intent = Intent(Intent.ACTION_VIEW, "opencode://last-session".toUri())
                .setPackage(pkg)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val launch = if (context.packageManager.resolveActivity(intent, 0) != null) {
                intent
            } else {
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
            overlayGranted -> CallFallback.Opened
            else -> CallFallback.MaybeBlocked
        }
    }

    /** Folio's one host: made on first use, never listening outside [press]. Main thread only. */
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

    /**
     * Up to [waitMs] for the widget's RemoteViews, then its clickable view: the first one, unless
     * there are several — then the one whose text or content description says "call".
     */
    private suspend fun awaitButton(root: View, waitMs: Long): View? {
        val until = SystemClock.uptimeMillis() + waitMs
        while (true) {
            clickables(root).let { found ->
                if (found.size == 1) return found.first()
                if (found.isNotEmpty()) {
                    return found.firstOrNull { describesCall(it) } ?: found.first()
                }
            }
            if (SystemClock.uptimeMillis() >= until) return null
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
