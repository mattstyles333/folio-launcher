package com.folio.launcher.data

import android.content.Context
import java.io.File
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
 * The ViewModel loads it synchronously at init, before the first state is published, and ignores
 * it when [StoredBoard.identity] isn't the configured server. [save] is atomic (a temp file renamed
 * over the old one) and is called off the main thread; [delete] removes it on a parse failure, a
 * 401, or a change of server or password.
 */
class BoardStore(context: Context) {

    private val dir: File = context.applicationContext.filesDir
    private val file = File(dir, FILE_NAME)
    private val temp = File(dir, "$FILE_NAME.tmp")

    /**
     * The board last written, or null when there is none, it can't be read, or this build doesn't
     * know its schema. A file that doesn't parse is deleted: it can only be damage, and the next
     * good read replaces it. A newer build's file (a higher schema) is only ignored, never deleted.
     */
    fun load(): StoredBoard? {
        val raw = runCatching { if (file.exists()) file.readText() else null }.getOrNull() ?: return null
        val schema = runCatching { JSONObject(raw).optInt("schema", 0) }.getOrDefault(0)
        if (schema > SCHEMA) return null
        if (schema != SCHEMA) {
            delete()
            return null
        }
        return runCatching { parse(raw) }.getOrElse {
            delete()
            null
        }
    }

    /** Replaces the stored board in one atomic rename. A failed write leaves the old file intact. */
    fun save(board: StoredBoard) {
        val raw = runCatching { write(board).toString() }.getOrNull() ?: return
        runCatching {
            temp.writeText(raw)
            if (!temp.renameTo(file)) {
                file.delete()
                temp.renameTo(file)
            }
        }
    }

    /** Removes the file; nothing to show for a server or a password that is no longer this one. */
    fun delete() {
        runCatching { file.delete() }
        runCatching { temp.delete() }
    }

    /** Every field this build needs, or a throw: a file that reads only in part is damage, not data. */
    private fun parse(raw: String): StoredBoard {
        val root = JSONObject(raw)
        val identity = root.optString("identity").takeIf { it.isNotEmpty() } ?: error("no identity")
        val readAtMs = root.optLong("readAtMs", 0L)
        if (readAtMs <= 0L) error("no read clock")
        val style = HomeStyle.entries.firstOrNull { it.name == root.optString("style") } ?: HomeStyle.Print
        val waiting = root.optJSONArray("waiting").rows()
        val running = root.optJSONArray("running").rows()
        val finished = root.optJSONArray("finished").rows()
        val rail = root.optJSONArray("rail").rows()
        return StoredBoard(
            identity = identity,
            readAtMs = readAtMs,
            style = style,
            rail = rail,
            groups = SessionGroups(
                waiting = waiting,
                running = running,
                finished = finished,
                unreadCount = root.optInt("unreadCount", 0),
                more = root.optBoolean("more", false),
            ),
        )
    }

    private fun write(board: StoredBoard): JSONObject = JSONObject().apply {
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
    private fun JSONArray?.rows(): List<BoardSession> {
        val array = this ?: return emptyList()
        return List(array.length()) { array.getJSONObject(it).toSession() }
    }

    companion object {
        /** A write this build can't read (a downgrade, say) is ignored, not deleted: a newer build can. */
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
        }

        private fun JSONObject.toSession(): BoardSession =
            BoardSession(
                rootId = getString("rootId"),
                openId = getString("openId"),
                title = getString("title"),
                state = SessionState.valueOf(getString("state")),
                sinceMs = getLong("sinceMs"),
                project = stringOrNull("project"),
                runningChildren = optInt("runningChildren", 0),
                askKind = stringOrNull("askKind")?.let { AskKind.valueOf(it) },
                askHeadline = stringOrNull("askHeadline"),
                askCount = optInt("askCount", 0),
                waitingSinceMs = longOrNull("waitingSinceMs"),
                startedMs = longOrNull("startedMs"),
                finishedMs = longOrNull("finishedMs"),
                unread = optBoolean("unread", false),
                viewedMs = longOrNull("viewedMs"),
            )

        private fun JSONObject.stringOrNull(name: String): String? =
            if (isNull(name)) null else optString(name).ifEmpty { null }

        private fun JSONObject.longOrNull(name: String): Long? =
            if (isNull(name)) null else optLong(name)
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
