package com.folio.launcher.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.folio.launcher.telemetry.Telemetry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

val Context.folioPrefs by preferencesDataStore(name = "folio_prefs", corruptionHandler = startOver("prefs.corrupt"))

/**
 * A store file that can't be parsed (flash damage, say) starts over empty instead of throwing:
 * Opagent is the home app, and an error escaping its state would crash it on every start.
 */
internal fun startOver(event: String) = ReplaceFileCorruptionHandler { e ->
    Telemetry.warn(event, null, mapOf("type" to (e.cause ?: e).javaClass.simpleName))
    emptyPreferences()
}

@Serializable
data class SlotPref(
    val packageName: String? = null,
    val activityName: String? = null,
    val pinned: Boolean = false,
)

/**
 * The last Settings › Car test (brief car-0), kept across restarts: when the notification was
 * posted (and how late), what the car (or the phone) heard back, and when it was marked read. The
 * reply is the owner's own test phrase — it is stored and shown, never logged and never sent
 * anywhere. A test that posted nothing leaves [failure] instead, so the row can say what stopped it
 * rather than looking like a car that ignored a message (brief car-0f).
 */
@Serializable
data class CarTest(
    /** Wall clock of the post; 0 = never posted. */
    val sentAtMs: Long = 0L,
    /** How much later than the wait's due time the post landed, ms; 0 = on time. */
    val lateMs: Long = 0L,
    /** The tap that began a wait (wall clock). Cleared by its post; left set by a process that died mid-wait. */
    val pendingAtMs: Long = 0L,
    /** Why the last attempt posted nothing, one of [CarTestFailure]; empty = nothing failed. */
    val failure: String = "",
    /** What came back, verbatim; empty until there is a reply. */
    val reply: String = "",
    val replyAtMs: Long = 0L,
    val readAtMs: Long = 0L,
)

/** The stored reasons a car test posted nothing (brief car-0f). The row turns each into words. */
object CarTestFailure {
    /** No notification permission, or the app's notifications are off. */
    const val PERMISSION = "permission"

    /** The app may post, but the "Car" channel itself is blocked. */
    const val CHANNEL = "channel"

    /** Notify went through and the notification still isn't in `activeNotifications`. */
    const val MISSING = "missing"
}

/**
 * The last "Call OpenCode" attempt (brief aa-2): when it was tried, what the press did, and what
 * Opagent did instead. Opagent cannot see the call itself start, so [press] is only ever "the widget's
 * own button was clicked"; the words in the row come from `CallPlan.result`. Kept across restarts.
 */
@Serializable
data class CarCall(
    /** Wall clock of the attempt; 0 = never tried. */
    val atMs: Long = 0L,
    /** One of the CallPlan words: pressed / not_set_up / didnt_load / failed; empty = nothing tried. */
    val press: String = "",
    /** The exception class for a press that threw; empty otherwise. */
    val type: String = "",
    /** What was tried instead of the press: opened / maybe_blocked / fallback_failed / not_installed. */
    val fallback: String = "",
)

const val DEFAULT_ACCENT: Int = 0xFFC4B8A8.toInt()

@Serializable
data class Prefs(
    val showClock: Boolean = true,
    val skippedRole: Boolean = false,
    val wallpaperSet: Boolean = false,
    val skippedWallpaper: Boolean = false,
    val accessOffered: Boolean = false,
    val slots: List<SlotPref> = List(Ranking.RAIL_SLOTS) { SlotPref() },
    val accent: Int = DEFAULT_ACCENT,
    val lastRailDay: Int = -1,
    val firstSeen: Map<String, Long> = emptyMap(),
    val silentHint: Boolean = false,
    val mediaHintDismissed: Boolean = false,
    /** Bing identity (OHR name) of the current print; empty when it's a local photo. */
    val bingId: String = "",
    val bingPrevId: String = "",
    val bingDay: Int = -1,
    /** The last Bing prints, newest first (the current one too): a random pick stays away from them. */
    val recentBingIds: List<String> = emptyList(),
    /** Your photos: the roll's files in Opagent's own storage, in the order picked; empty when there's none. */
    val rollFiles: List<String> = emptyList(),
    /** Position in [rollFiles] of the current print; -1 when it isn't one of your photos. */
    val rollAt: Int = -1,
    /** The same for the previous print: Previous print swaps the two, as it does [bingId] and [bingPrevId]. */
    val rollPrevAt: Int = -1,
    /** Day the current one of your photos became the print: the first unlock after it shows the next. */
    val rollDay: Int = -1,
    /** Old installs stored archive list positions. Only [migrated] reads them. */
    val bingIndex: Int = -1,
    val bingPrevIndex: Int = -1,
    val quoteSalt: Int = 0,
    /** Bank index Jev fitted to the current / previous Bing print; -1 is the plain daily pick. */
    val quoteFit: Int = -1,
    val quotePrevFit: Int = -1,
    val hiddenPackages: List<String> = emptyList(),
    /** Explicit Ask choice: an AI app package. Empty = never picked (the first installed AI app). */
    val aiPackage: String = "",
    /** Pasted in Settings. Never built into the APK: the repo and its Releases are public. */
    val openRouterKey: String = "",
    /** The user's own OpenCode server: https base URL only, and the server password (Basic auth). */
    val openCodeUrl: String = "",
    val openCodePassword: String = "",
    /** Home style (brief sh-1): null = automatic — Sessions when OpenCode is configured, else Print. */
    val homeStyle: HomeStyle? = null,
    /** Pass motion speed dial: Calm, Normal, or Lively. */
    val motionSpeed: MotionSpeed = MotionSpeed.Normal,
    /** Epoch day the once-a-day "Service." inbox-zero clear last played. */
    val serviceDay: Int = -1,
    /** Finished runs already seen on this phone: rootId → the finishedMs that was read (brief sh-1). */
    val openCodeSeen: Map<String, Long> = emptyMap(),
    /** When the board's groups were first computed; a finish before it counts as read (brief sh-1). */
    val openCodeSeenBaseline: Long = 0L,
    /**
     * Settled ask timestamps, ask id (form or permission id) → ms (brief sh-1f note 3): the first
     * resolution is kept so a restart can't re-read a newer time and make an old ask look fresh.
     */
    val openCodeAskTimes: Map<String, Long> = emptyMap(),
    /** Crash reports, errors and start-up time to the build's diagnostics endpoint (never content). On by default. */
    val diagnostics: Boolean = true,
    /** Settings › Car's last test message (brief car-0): the one notification Android Auto can take. */
    val carTest: CarTest = CarTest(),
    /**
     * Settings › Car › "Android Auto app" (brief aa-1): whether Opagent's media service is switched on
     * for Android Auto. Off by default; it mirrors the component's own enabled setting, which is
     * what Android Auto reads.
     */
    val androidAutoApp: Boolean = false,
    /**
     * "Call OpenCode" (brief aa-2): the widget id Opagent holds of the OpenCode app's own Start-call
     * widget, 0 = nothing held. Only Settings › Car sets it, and Forget releases it.
     */
    val carCallWidget: Int = 0,
    /** The last press's result, kept across restarts (brief aa-2). */
    val carCall: CarCall = CarCall(),
    /**
     * The widget id this app allocated and is waiting for Android's consent to bind (brief aa-2f):
     * 0 = none. Written before the consent screen opens, so a process death can still settle it.
     */
    val carCallPending: Int = 0,
    /** A setup step that threw, one line for the row ("Couldn't ask Android: …"); empty = none. */
    val carCallError: String = "",
) {
    val isBingPrint: Boolean get() = bingId.isNotEmpty()

    val isRollPrint: Boolean get() = rollAt in rollFiles.indices

    /** Old installs stored a position in the day's archive; keep "this is a Bing print" across the upgrade. */
    fun migrated(): Prefs {
        if (bingIndex < 0 && bingPrevIndex < 0) return this
        return copy(
            bingId = bingId.ifEmpty { if (bingIndex >= 0) LEGACY_BING_ID else "" },
            bingPrevId = bingPrevId.ifEmpty { if (bingPrevIndex >= 0) LEGACY_BING_ID else "" },
            bingIndex = -1,
            bingPrevIndex = -1,
        )
    }

    companion object {
        const val LEGACY_BING_ID = "legacy"
    }
}

/**
 * The home style this store resolves to (brief sh-3): the stored choice, but only while OpenCode is
 * configured — there is no pass to show and nothing in Settings to switch while it isn't, so a
 * disconnected server is always Print. Untouched, it is Sessions once OpenCode is configured.
 */
fun Prefs.resolvedHomeStyle(): HomeStyle =
    if (openCodeUrl.isEmpty() || openCodePassword.isEmpty()) {
        HomeStyle.Print
    } else {
        homeStyle ?: HomeStyle.Sessions
    }

/** Prefs as one JSON blob. */
class PrefsStore private constructor(private val ds: DataStore<Preferences>) {
    constructor(context: Context) : this(context.applicationContext.folioPrefs)

    val data: Flow<Prefs> = ds.data.map { prefs ->
        prefs[KEY]?.let { read(it) } ?: Prefs()
    }.distinctUntilChanged()

    suspend fun update(transform: (Prefs) -> Prefs) {
        ds.edit { prefs ->
            val current = prefs[KEY]?.let { readOrKeep(it, prefs) } ?: Prefs()
            val next = transform(current).let { p -> p.copy(slots = Ranking.railSlots(p.slots)) }
            // Removing the key in Settings removes every copy of it, a kept blob's too.
            if (current.openRouterKey.isNotEmpty() && next.openRouterKey.isEmpty()) prefs.remove(BAD_KEY)
            prefs[KEY] = json.encodeToString(next)
        }
    }

    companion object {
        /** On a store of the caller's own: tests hand in a file of their own. */
        internal fun on(ds: DataStore<Preferences>) = PrefsStore(ds)

        private val KEY = stringPreferencesKey("prefs_json")

        /** A blob this build couldn't read, kept as it was for a build that can. */
        private val BAD_KEY = stringPreferencesKey("prefs_json_bad")

        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            // An explicit null (from a field that was nullable once) reads as the default.
            coerceInputValues = true
        }

        /** The stored blob; if it doesn't read as a whole, every field of it that still does. */
        internal fun read(raw: String): Prefs? =
            (runCatching { json.decodeFromString<Prefs>(raw) }.getOrNull() ?: salvage(raw))?.migrated()

        /**
         * Before a write. A blob this build can't read (a field changed type, say) is kept as it was,
         * and the write goes on from every field that still reads: the defaults would replace the
         * key, pins and hidden apps for good.
         */
        private fun readOrKeep(raw: String, prefs: MutablePreferences): Prefs {
            val whole = runCatching { json.decodeFromString<Prefs>(raw) }
            whole.exceptionOrNull()?.let { e ->
                prefs[BAD_KEY] = raw
                Telemetry.warn("prefs.decode_failed", null, mapOf("type" to e.javaClass.simpleName))
            }
            return (whole.getOrNull() ?: salvage(raw) ?: Prefs()).migrated()
        }

        /** Each top-level field that reads on its own; the others take their defaults. Null if it isn't JSON. */
        private fun salvage(raw: String): Prefs? = runCatching {
            val readable = json.parseToJsonElement(raw).jsonObject.filter { (name, value) ->
                runCatching { json.decodeFromJsonElement(Prefs.serializer(), JsonObject(mapOf(name to value))) }.isSuccess
            }
            json.decodeFromJsonElement(Prefs.serializer(), JsonObject(readable))
        }.getOrNull()
    }
}
