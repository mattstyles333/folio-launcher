package com.folio.launcher.phone

import android.content.Context

/** The one registry of phone tools: later slices add a line each. */
internal object PhoneTools {
    fun all(app: Context): List<PhoneTool> = listOf(
        StatusTool(app),
        LocationTool(app),
        CalendarTool(app),
        NotificationsTool(app),
        ClipboardTool(app),
        HomeShowTool(app),
        HomeReadTool(app),
    )
}
