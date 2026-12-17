package com.folio.launcher.data

import android.content.Context
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject

/**
 * The last good board, kept on disk so the home opens on the sessions it left off on and updates
 * them in place (brief fl-1) — no photo first, no pass a moment later.
 *
 * A plain file in `filesDir` (`board.json`, a few KB), written by hand with `org.json` and no new
 * dependency. The file is pure data: the rows the pass and the rail draw, the groups they were
 * grouped into at the read, the read's wall clock, the resolved home style and the server's
 * normalised base URL. No credential is ever written; the password is not part of an identity.
 *
 * The ViewModel loads it synchronously at init, alongside one read of the prefs, and ignores it when
 * [StoredBoard.identity] isn't the configured server. All writes and deletes go through one serial
 * writer off the main thread (brief fl-1b): each replace is atomic (a temp file moved over the old
 * one, which survives a failed write), and every invalidation bumps a generation so a save queued
 * before a 401 or a password change can't recreate the file that change removed.
 */
class BoardStore(context: Context) {

    private val dir: File = context.applicationContext.filesDir
    private val file = File(dir, FILE_NAME)
    private val temp = File(dir, "$FILE_NAME.tmp")

    /** The one writer: saves and deletes apply in the order they were asked for, never on main. */
    private val writer = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "board-store").apply { isDaemon = true }
    }

    /** Bumped by every invalidation; a save carrying an older epoch is dropped, not written. */
    @Volatile
    private var epoch = 0L

    /** The epoch a read belongs to: taken before its fetch, so a 401 during it drops its save. */
    fun generation(): Long = epoch

    /**
     * The board last written, or null when there is none, it can't be read, or its schema isn't this
     * build's. A file declaring another schema (an older or a newer build's) is left alone. A file
     * claiming this schema and then missing a required field, or holding a bad one, is damage: it is
     * removed, never drawn as a partial board.
     */
    fun load(): StoredBoard? {
        val raw = runCatching { if (file.exists()) file.readText() else null }.getOrNull() ?: return null
        val root = runCatching { JSONObject(raw) }.getOrElse {
            dropCorrupt()
            return null
        }
        if (root.optInt("schema", 0) != SCHEMA) return null
        return runCatching { parse(root) }.getOrElse {
            dropCorrupt()
            null
        }
    }

    /**
     * Queues a replace. [onSaved] hears whether the file really changed, so the caller records "last
     * saved" only after the fact; a failed write leaves the previous snapshot in place.
     */
    fun save(board: StoredBoard, at: Long, onSaved: (Boolean) -> Unit = {}) {
        writer.execute {
            val raw = runCatching { toJson(board).toString() }.getOrNull()
            val written = raw != null && at == epoch && write(raw)
            onSaved(written)
        }
    }

    /** Forgets the stored board and removes its file, off main, ahead of any later save. */
    fun invalidate() {
        epoch += 1
        writer.execute { deleteFiles() }
    }

    private fun write(raw: String): Boolean {
        val moved = runCatching {
            temp.writeText(raw)
            replace()
        }.getOrDefault(false)
        if (!moved) runCatching { temp.delete() }
        return moved
    }

    /** One replace, atomically where the filesystem allows it: the old file survives a failure. */
    private fun replace(): Boolean = try {
        Files.move(
            temp.toPath(),
            file.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE,
        )
        true
    } catch (e: AtomicMoveNotSupportedException) {
        runCatching {
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }.isSuccess
    }

    /** A damaged file, off main like every other removal. */
    private fun dropCorrupt() {
        epoch += 1
        writer.execute { deleteFiles() }
    }

    private fun deleteFiles() {
        runCatching { file.delete() }
        runCatching { temp.delete() }
    }

    /** Every field this build needs, or a throw: a file that reads only in part is damage, not data. */
    private fun parse(root: JSONObject): StoredBoard {
        val identity = root.getString("identity")
        if (identity.isEmpty()) error("no identity")
        val readAtMs = root.getLong("readAtMs")
        if (readAtMs <= 0L) error("no read clock")
        val style = HomeStyle.entries.firstOrNull { it.name == root.getString("style") }
            ?: error("unknown style")
        return StoredBoard(
            identity = identity,
            readAtMs = readAtMs,
            style = style,
            rail = root.getJSONArray("rail").rows(),
            groups = SessionGroups(
                waiting = root.getJSONArray("waiting").rows(),
                running = root.getJSONArray("running").rows(),
                finished = root.getJSONArray("finished").rows(),
                unreadCount = root.getInt("unreadCount"),
                more = root.getBoolean("more"),
            ),
        )
    }

    private fun toJson(board: StoredBoard): JSONObject = JSONObject().apply {
        put("schema", SCHEMA)
        put("identity", board.identity)
        put("readAtMs", board.readAtMs)
        put("style", board.style.name)
        put("waiting", JSONArray().also { array -> board.groups.waiting.forEach { array.put(it.toJson()) } })
        put("running", JSONArray().also { array -> board.groups.running.forEach { array.put(it.toJson()) } })
        put("finished", JSONArray().also { array -> board.groups.finished.forEach { array.put(it.toJson()) } })
        put("unreadCount", board.groups.unreadCount)
        put("more", board.groups.more)
        put("rail", JSONArray().also { array -> board.rail.forEach { array.put(it.toJson()) } })
    }

    /** Every row, or a throw: one row that doesn't read makes the whole file damage, not a short board. */
    private fun JSONArray.rows(): List<BoardSession> = List(length()) { getJSONObject(it).toSession() }

    companion object {
        /** The only layout this build writes and reads; any other value is another build's file. */
        private const val SCHEMA = 1
        private const val FILE_NAME = "board.json"

        private fun BoardSession.toJson(): JSONObject = JSONObject().apply {
            put("rootId", rootId)
            put("openId", openId)
            put("title", title)
            put("state", state.name)
            put("sinceMs", sinceMs)
            put("project", project ?: JSONObject.NULL)
            put("runningChildren", runningChildren)
            put("askKind", askKind?.name ?: JSONObject.NULL)
            put("askHeadline", askHeadline ?: JSONObject.NULL)
            put("askCount", askCount)
            put("waitingSinceMs", waitingSinceMs ?: JSONObject.NULL)
            put("startedMs", startedMs ?: JSONObject.NULL)
            put("finishedMs", finishedMs ?: JSONObject.NULL)
            put("unread", unread)
            put("viewedMs", viewedMs ?: JSONObject.NULL)
            nowLine?.let { put("nowLine", it) }
            stepLine?.let { put("stepLine", it) }
            saidLine?.let { put("saidLine", it) }
        }

        private fun JSONObject.toSession(): BoardSession =
            BoardSession(
                rootId = getString("rootId"),
                openId = getString("openId"),
                title = getString("title"),
                state = SessionState.valueOf(getString("state")),
                sinceMs = getLong("sinceMs"),
                project = stringOrNull("project"),
                runningChildren = getInt("runningChildren"),
                askKind = stringOrNull("askKind")?.let { AskKind.valueOf(it) },
                askHeadline = stringOrNull("askHeadline"),
                askCount = getInt("askCount"),
                waitingSinceMs = longOrNull("waitingSinceMs"),
                startedMs = longOrNull("startedMs"),
                finishedMs = longOrNull("finishedMs"),
                unread = getBoolean("unread"),
                viewedMs = longOrNull("viewedMs"),
                nowLine = stringOrNull("nowLine"),
                stepLine = stringOrNull("stepLine"),
                saidLine = stringOrNull("saidLine"),
            )

        private fun JSONObject.stringOrNull(name: String): String? =
            if (isNull(name)) null else getString(name).ifEmpty { null }

        private fun JSONObject.longOrNull(name: String): Long? =
            if (isNull(name)) null else getLong(name)
    }
}

/**
 * What [BoardStore] keeps: the server it belongs to, the read's wall clock, the home style at that
 * read, the rail's rows and the pass's three groups (with the board's "more" and unread count).
 * The groups are already what the read drew, so the first frame has exactly the last view.
 */
data class StoredBoard(
    /** The normalised https base URL the board was read from; never the password. */
    val identity: String,
    /** Wall clock of the read (epoch ms), what every timer and age on these rows stands at. */
    val readAtMs: Long,
    /** The resolved home style at the read: Sessions or Print. */
    val style: HomeStyle,
    /** The rail's own rows (board order, capped) at the read. */
    val rail: List<BoardSession>,
    /** The pass's three lists as the read grouped them. */
    val groups: SessionGroups,
) {
    /** The board the ViewModel hands on, rebuilt from what it needs: every group row and the rail. */
    val board: SessionBoard
        get() = SessionBoard(
            sessions = rail,
            fetchedAtElapsedMs = 0L,
            projects = emptyList(),
            all = groups.waiting + groups.running + groups.finished,
            more = groups.more,
        )
}
