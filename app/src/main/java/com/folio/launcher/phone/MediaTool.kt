package com.folio.launcher.phone

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import androidx.core.app.NotificationManagerCompat
import com.folio.launcher.FolioApp
import com.folio.launcher.data.FolioSessionListener
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * What the phone's active media session is playing, read the same way the now-playing strip is.
 * Read-only and on demand; needs the notification access Settings › Now playing grants, and
 * returns `{"playing": false}` when no session is active. Nothing is logged or kept.
 */
internal class MediaTool(private val app: Context) : PhoneTool {
    override val name: String = "media"
    override val title: String = "Media"
    override val description: String =
        "Reads what is playing in the phone's active media session: whether it is playing, the app, title and artist when known. Only available when the owner has given Opagent notification access."
    override val inputSchema: JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {}
        put("additionalProperties", false)
    }
    override val needs: List<String> = emptyList()

    override suspend fun call(args: JsonObject): PhoneToolResult {
        val access = runCatching {
            app.packageName in NotificationManagerCompat.getEnabledListenerPackages(app)
        }.getOrDefault(false)
        if (!access) return PhoneToolResult(OFF, isError = true)
        return try {
            val info = withContext(Dispatchers.IO) { read() }
                ?: return PhoneToolResult("""{"playing":false}""")
            val body = buildJsonObject {
                put("playing", info.playing)
                if (info.app != null) put("app", info.app)
                if (info.title != null) put("title", info.title)
                if (info.artist != null) put("artist", info.artist)
            }
            PhoneToolResult(body.toString())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PhoneToolResult("""{"playing":false}""")
        }
    }

    private data class Info(
        val playing: Boolean,
        val app: String?,
        val title: String?,
        val artist: String?,
    )

    private fun read(): Info? {
        val manager = app.getSystemService(MediaSessionManager::class.java) ?: return null
        val listener = ComponentName(app, FolioSessionListener::class.java)
        val controllers = runCatching { manager.getActiveSessions(listener) }.getOrNull().orEmpty()
        val controller = pick(controllers) ?: return null
        val metadata = controller.metadata
        val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }
        val artist = (metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST))
            ?.takeIf { it.isNotBlank() }
        val pkg = controller.packageName?.takeIf { it.isNotBlank() }
        return Info(
            playing = controller.playbackState?.isActive == true,
            app = pkg?.let(::label),
            title = title,
            artist = artist,
        )
    }

    private fun pick(list: List<MediaController>): MediaController? {
        val playing = list.filter { it.playbackState?.isActive == true }
        val paused = list.filter { it.playbackState?.state == PlaybackState.STATE_PAUSED }
        return playing.firstOrNull { it.packageName.contains("spotify", ignoreCase = true) }
            ?: playing.firstOrNull()
            ?: paused.firstOrNull { it.packageName.contains("spotify", ignoreCase = true) }
            ?: paused.firstOrNull()
    }

    private fun label(pkg: String): String {
        val folio = app.applicationContext as? FolioApp
        val apps = runCatching { folio?.appRepository?.apps?.value }.getOrNull().orEmpty()
        return apps.firstOrNull { it.packageName == pkg }?.label ?: pkg
    }

    private companion object {
        const val OFF = "Notification access is off for Opagent."
    }
}
