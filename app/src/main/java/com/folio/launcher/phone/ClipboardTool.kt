package com.folio.launcher.phone

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * The text currently on the phone's clipboard, read on demand while Opagent is in front (the
 * clipboard only gives up its clip to the focused app, and the tool server runs only on screen).
 * Text marked sensitive is refused; nothing is kept or logged.
 */
internal class ClipboardTool(private val app: Context) : PhoneTool {
    override val name: String = "clipboard"
    override val title: String = "Clipboard"
    override val description: String =
        "Reads the text currently on the phone's clipboard. Ask only when the owner refers to something he copied."
    override val inputSchema: JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {}
        put("additionalProperties", false)
    }
    override val needs: List<String> = emptyList()

    override suspend fun call(args: JsonObject): PhoneToolResult {
        val read = withContext(Dispatchers.Main) { readClip() }
        return when (read) {
            ClipResult.Empty -> PhoneToolResult("""{"text":""}""")
            ClipResult.Sensitive -> PhoneToolResult("The clipboard holds something marked sensitive.", isError = true)
            ClipResult.Unavailable -> PhoneToolResult("The clipboard can't be read right now.", isError = true)
            is ClipResult.Text -> {
                val cut = read.value.length > MAX_CHARS
                val value = if (cut) read.value.take(MAX_CHARS) else read.value
                val body = buildJsonObject {
                    put("text", value)
                    put("truncated", cut)
                }
                PhoneToolResult(body.toString())
            }
        }
    }

    private sealed interface ClipResult {
        data object Empty : ClipResult
        data object Sensitive : ClipResult
        data object Unavailable : ClipResult
        data class Text(val value: String) : ClipResult
    }

    private fun readClip(): ClipResult = try {
        val clipboard = app.getSystemService(ClipboardManager::class.java)
            ?: return ClipResult.Unavailable
        if (!clipboard.hasPrimaryClip()) return ClipResult.Empty
        val clip = clipboard.primaryClip ?: return ClipResult.Unavailable
        if (isSensitive(clip.description)) return ClipResult.Sensitive
        if (clip.itemCount <= 0) return ClipResult.Empty
        val text = clip.getItemAt(0)?.text?.toString() ?: return ClipResult.Empty
        if (text.isEmpty()) ClipResult.Empty else ClipResult.Text(text)
    } catch (_: SecurityException) {
        ClipResult.Unavailable
    } catch (_: RuntimeException) {
        ClipResult.Unavailable
    }

    private fun isSensitive(description: ClipDescription?): Boolean {
        val extras = description?.extras ?: return false
        return SENSITIVE_KEYS.any { key ->
            runCatching { extras.getBoolean(key, false) }.getOrDefault(false)
        }
    }

    private companion object {
        const val MAX_CHARS = 2000

        // The flag was moved into ClipDescription.EXTRA_IS_SENSITIVE at API 33; the literal was its key before.
        val SENSITIVE_KEYS = listOf(ClipDescription.EXTRA_IS_SENSITIVE, "android.content.extra.IS_SENSITIVE")
    }
}
