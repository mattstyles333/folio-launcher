package com.folio.launcher.phone

import android.content.Context
import com.folio.launcher.FolioApp
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Today's and yesterday's health from Health Connect on the phone: steps, active calories,
 * resting heart rate, HRV, main sleep and exercise sessions. Read-only and on-device; numbers and
 * times only, never titles beyond an exercise session's own title. Health Connect permissions are
 * granted in Settings › Health, so this tool needs no Android runtime permission of its own.
 */
internal class HealthTool(private val app: Context) : PhoneTool {
    override val name: String = "health"
    override val title: String = "Health"
    override val description: String =
        "Reads the owner's health from Health Connect for today and yesterday: steps, active calories, resting heart rate, HRV, main sleep (times and stage minutes) and exercise sessions (title, type, start and end). Numbers and times only."
    override val inputSchema: JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {}
        put("additionalProperties", false)
    }
    override val needs: List<String> = emptyList()

    override suspend fun call(args: JsonObject): PhoneToolResult {
        val folio = app.applicationContext as? FolioApp
            ?: return PhoneToolResult(UNAVAILABLE, isError = true)
        return try {
            PhoneToolResult(folio.healthReader.read(System.currentTimeMillis()).toString())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PhoneToolResult(UNAVAILABLE, isError = true)
        }
    }

    private companion object {
        const val UNAVAILABLE = "Health Connect can't be read right now."
    }
}
