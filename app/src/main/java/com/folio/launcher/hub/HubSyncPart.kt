package com.folio.launcher.hub

import com.folio.launcher.telemetry.Telemetry
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** Calls are serial under HubSync's mutex. Fresh requests must not carry old hub state. */
internal interface HubSyncPart {
    val name: String
    fun requestFields(fresh: Boolean): Map<String, JsonElement>
    /** Persist the new base before dropping optimistic events. A failed write leaves them retryable. */
    fun beforeAck(response: JsonObject, sent: List<JsonObject>) {}
    suspend fun apply(response: JsonObject, fresh: Boolean)
}

internal suspend inline fun List<HubSyncPart>.eachPart(action: (HubSyncPart) -> Unit) {
    for (part in this) {
        try {
            action(part)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            Telemetry.warn("hub.part", attrs = mapOf("part" to part.name, "error" to e.javaClass.simpleName))
        }
    }
}
