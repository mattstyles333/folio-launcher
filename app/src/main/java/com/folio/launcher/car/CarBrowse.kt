package com.folio.launcher.car

import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import com.folio.launcher.data.BoardSession
import com.folio.launcher.data.SessionGroups
import com.folio.launcher.data.SessionSpeech

/**
 * Opagent's browse tree for Android Auto (brief aa-1, behaviour 3): the tabs, their sessions as
 * playable items, and the media ids the session and the player hand back and forth. Values in,
 * [MediaItem]s out — no Android service, no network, no clock beyond the [nowMs] the caller read.
 *
 * Android Auto takes the root's children as navigational tabs (browsable items only, at most four)
 * and does not paginate, so the tree is flat: root → tab → every session, in the board's own order
 * (`SessionRules.groups`: waiting oldest first, running longest first, finished failed / unread /
 * read). Counts sit in the tab titles, so the car shows them without asking for the lists. The
 * fourth tab is brief aa-2's Call: one row, an action rather than a session, which presses the
 * OpenCode app's own Start-call button instead of reading anything.
 */
enum class CarTab(val key: String, val title: String) {
    NeedsYou("needs", "Needs you"),
    Running("running", "Running"),
    Finished("finished", "Finished"),

    /** Brief aa-2: the one Call OpenCode row, beside the three session lists. */
    Call("call", "Call"),
    ;

    companion object {
        fun of(key: String): CarTab? = entries.firstOrNull { it.key == key }
    }
}

/**
 * The monochrome vector each list and item is drawn with, as `android.resource://` URIs: artwork
 * must be a local URI that resolves to a bitmap or vector drawable, never a bitmap in the bundle
 * (media-artwork), and the car shades it for the night.
 */
data class CarArtwork(val session: Uri, val waiting: Uri, val running: Uri, val finished: Uri) {
    fun tab(tab: CarTab): Uri = when (tab) {
        CarTab.NeedsYou -> waiting
        CarTab.Running -> running
        CarTab.Finished -> finished
        // The call is an action, not a list of sessions: it borrows the session glyph.
        CarTab.Call -> session
    }
}

object CarBrowse {
    /** The library root: no item of its own, only the tabs. */
    const val ROOT = "root"

    /** A tab with no sessions still says something (behaviour 3). */
    const val EMPTY = "Nothing here"

    /** The tree is read at most this often; the car's own reads and the 10 s refresh share it. */
    const val FRESH_MS = 10_000L

    private const val TAB = "tab:"
    private const val SESSION = "s:"
    private const val OFFLINE = "offline"

    /** The browsable media id of a tab. */
    fun tabId(tab: CarTab): String = "$TAB${tab.key}"

    /** The tab a browsable parent id names, or null (the root, an offline item, a session). */
    fun tabOf(parentId: String): CarTab? =
        if (parentId.startsWith(TAB)) CarTab.of(parentId.removePrefix(TAB)) else null

    /** Brief aa-2: the one playable row of the Call tab. It is never a session and never queued. */
    const val CALL = "call"

    /** True when a playable media id is the Call row rather than a session. */
    fun isCall(mediaId: String): Boolean = mediaId == CALL

    /** The playable media id of one session in [tab]: its root id is what the reader needs. */
    fun sessionId(tab: CarTab, rootId: String): String = "$SESSION${tab.key}:$rootId"

    /** The tab a playable session media id belongs to, or null when it isn't one. */
    fun tabOfSession(mediaId: String): CarTab? =
        if (mediaId.startsWith(SESSION)) {
            CarTab.of(mediaId.removePrefix(SESSION).substringBefore(':'))
        } else {
            null
        }

    /** The session's root id from a playable media id, or null when it isn't one. */
    fun rootIdOf(mediaId: String): String? =
        if (mediaId.startsWith(SESSION)) {
            mediaId.removePrefix(SESSION).substringAfter(':', "").takeIf { it.isNotEmpty() }
        } else {
            null
        }

    /** The library root item: browsable, and its children are the tabs. */
    fun root(art: CarArtwork): MediaItem = MediaItem.Builder()
        .setMediaId(ROOT)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle("Opagent")
                .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                .setIsBrowsable(true)
                .setIsPlayable(false)
                .setArtworkUri(art.session)
                .build(),
        )
        .build()

    /**
     * The root's children: the tabs with their counts ("Needs you (2)"), each staying even at zero.
     * While the list isn't live the titles say so; when there is no OpenCode to read at all (or the
     * password was refused) the session lists give way to the one line telling the owner to open
     * Opagent. The Call row needs no server, so it stays beside that line (brief aa-2).
     */
    fun rootChildren(groups: SessionGroups, live: Boolean, connected: Boolean, art: CarArtwork): List<MediaItem> {
        if (!connected) return listOf(offline(art), tabItem(CarTab.Call, 1, live, art))
        return CarTab.entries.map { tab -> tabItem(tab, sessions(tab, groups).size, live, art) }
    }

    /** One tab as the root lists it: browsable, its count in the title. */
    fun tabItem(tab: CarTab, count: Int, live: Boolean, art: CarArtwork): MediaItem {
        // The Call tab has one action in it, so a count says nothing (brief aa-2).
        val title = if (tab == CarTab.Call) {
            tab.title
        } else {
            "${tab.title} ($count)" + (if (live) "" else NOT_LIVE)
        }
        return MediaItem.Builder()
            .setMediaId(tabId(tab))
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setArtworkUri(art.tab(tab))
                    .build(),
            )
            .build()
    }

    /** One tab's children: its sessions in the board's order, or one line saying there are none. */
    fun tabChildren(
        tab: CarTab,
        groups: SessionGroups,
        nowMs: Long,
        art: CarArtwork,
        redact: List<String> = emptyList(),
    ): List<MediaItem> {
        val sessions = sessions(tab, groups)
        if (sessions.isEmpty()) return listOf(empty(art))
        return sessions.map { session -> sessionItem(tab, session, nowMs, art, redact) }
    }

    /**
     * One tab's queue for playback: its sessions only, never the "Nothing here" placeholder, in the
     * board's order. A skip walks this list; a tab with no sessions queues nothing.
     */
    fun queue(
        tab: CarTab,
        groups: SessionGroups,
        nowMs: Long,
        art: CarArtwork,
        redact: List<String> = emptyList(),
    ): List<MediaItem> = sessions(tab, groups).map { session -> sessionItem(tab, session, nowMs, art, redact) }

    /** The sessions one tab lists, in the order [SessionGroups] already sorted them. */
    fun sessions(tab: CarTab, groups: SessionGroups): List<BoardSession> = when (tab) {
        CarTab.NeedsYou -> groups.waiting
        CarTab.Running -> groups.running
        CarTab.Finished -> groups.finished
        // The Call tab lists one action, never a session (brief aa-2).
        CarTab.Call -> emptyList()
    }

    /**
     * The Call tab's one row (brief aa-2): "Call OpenCode", with what the setup or the last press
     * says under it. Playing it presses the OpenCode app's own button; nothing is read aloud.
     */
    fun callItem(subtitle: String, art: CarArtwork): MediaItem = MediaItem.Builder()
        .setMediaId(CALL)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle("Call OpenCode")
                .setArtist(subtitle)
                .setAlbumTitle(SessionSpeech.ALBUM)
                .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                .setIsPlayable(true)
                .setIsBrowsable(false)
                .setArtworkUri(art.tab(CarTab.Call))
                .build(),
        )
        .build()

    /**
     * One session as the car lists and plays it: the title, the one subtitle line
     * ([SessionSpeech.subtitle]) as the artist, "OpenCode" as the album, and the monochrome glyph.
     */
    fun sessionItem(
        tab: CarTab,
        session: BoardSession,
        nowMs: Long,
        art: CarArtwork,
        redact: List<String> = emptyList(),
    ): MediaItem =
        MediaItem.Builder()
            .setMediaId(sessionId(tab, session.rootId))
            .setMediaMetadata(
                MediaMetadata.Builder()
                    // The title is the session's own text: the same cleaner as speech, secrets too.
                    .setTitle(SessionSpeech.clean(session.title, redact))
                    .setArtist(SessionSpeech.subtitle(session, nowMs, redact))
                    .setAlbumTitle(SessionSpeech.ALBUM)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                    .setIsPlayable(true)
                    .setIsBrowsable(false)
                    .setArtworkUri(art.session)
                    .build(),
            )
            .build()

    /** What one parent's children look like now: the refresh only notifies a tab whose line changed. */
    fun signature(items: List<MediaItem>, live: Boolean): String = buildString {
        append(if (live) "live" else "stale")
        for (item in items) {
            append('\u0000').append(item.mediaId)
            append('\u0001').append(item.mediaMetadata.title?.toString().orEmpty())
            append('\u0002').append(item.mediaMetadata.artist?.toString().orEmpty())
        }
    }

    private fun offline(art: CarArtwork): MediaItem = MediaItem.Builder()
        .setMediaId(OFFLINE)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(SessionSpeech.OFFLINE)
                .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                .setIsBrowsable(true)
                .setIsPlayable(false)
                .setArtworkUri(art.session)
                .build(),
        )
        .build()

    private fun empty(art: CarArtwork): MediaItem = MediaItem.Builder()
        .setMediaId("empty")
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(EMPTY)
                .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                .setIsBrowsable(true)
                .setIsPlayable(false)
                .setArtworkUri(art.session)
                .build(),
        )
        .build()

    private const val NOT_LIVE = " (not live)"
}
