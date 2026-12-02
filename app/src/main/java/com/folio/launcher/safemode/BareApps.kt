package com.folio.launcher.safemode

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.os.UserHandle

/**
 * One app the bare home can launch. Deliberately not [com.folio.launcher.data.LaunchableApp]: bare
 * mode shares nothing with the app list that may be crashing (rule E).
 */
internal data class BareApp(
    val label: String,
    val component: ComponentName,
    val user: UserHandle,
)

/**
 * The installed launcher apps, alphabetical, for the bare home's own list. Opagent is the Home app,
 * so `LauncherApps` answers without extra access; the PackageManager query is the fallback (the
 * manifest already declares the `MAIN`/`LAUNCHER` query). Every step is wrapped: an empty list is
 * still a usable safe-mode home, a throw here isn't (rule E, F).
 */
internal fun installedApps(context: Context): List<BareApp> {
    val own = context.packageName
    val viaLauncher = runCatching {
        val launcherApps = context.getSystemService(LauncherApps::class.java) ?: return@runCatching null
        launcherApps.getActivityList(null, Process.myUserHandle()).mapNotNull { info ->
            val label = runCatching { info.label?.toString() }.getOrNull()?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            if (info.componentName.packageName == own) return@mapNotNull null
            BareApp(label, info.componentName, info.user)
        }
    }.getOrNull()
    val apps = viaLauncher?.takeIf { it.isNotEmpty() } ?: packageManagerApps(context, own)
    return apps.distinctBy { "${it.component.flattenToString()}/${it.user.hashCode()}" }
        .sortedBy { it.label.lowercase() }
}

private fun packageManagerApps(context: Context, own: String): List<BareApp> = runCatching {
    val pm = context.packageManager
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    val matches = if (Build.VERSION.SDK_INT >= 33) {
        pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
    } else {
        @Suppress("DEPRECATION")
        pm.queryIntentActivities(intent, 0)
    }
    matches.mapNotNull { info ->
        val activity = info.activityInfo ?: return@mapNotNull null
        if (activity.packageName == own) return@mapNotNull null
        val label = runCatching { activity.loadLabel(pm).toString() }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: return@mapNotNull null
        BareApp(label, ComponentName(activity.packageName, activity.name), Process.myUserHandle())
    }
}.getOrElse { emptyList() }

/** Launch [this] app; every route is wrapped, so a refused start does nothing (rule F). */
internal fun BareApp.launch(context: Context) {
    val started = runCatching {
        val launcherApps = context.getSystemService(LauncherApps::class.java) ?: return@runCatching false
        launcherApps.startMainActivity(component, user, null, null)
        true
    }.getOrDefault(false)
    if (started) return
    runCatching {
        context.startActivity(
            Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setComponent(component),
        )
    }
}
