package com.folio.launcher.hub

import android.os.SystemClock
import com.folio.launcher.FolioApp
import com.folio.launcher.phone.AgentHands
import com.folio.launcher.phone.LayoutSetTool
import com.folio.launcher.phone.PhoneTools
import com.folio.launcher.phone.SettingsSetTool
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Keep receipts even after acknowledgement or reconnect. Never store a command payload. */
internal class OutboxPart(private val app: FolioApp) : HubSyncPart {
    override val name = "outbox"
    private val file = File(app.filesDir, "hub_receipts.json")
    private val validId = Regex("[A-Za-z0-9_.:-]{1,64}")
    private var sent = emptySet<String>()

    @Serializable
    private data class Receipt(val result: String, val at: String, val expires: String, val pendingFor: String?)

    private fun read(): MutableMap<String, Receipt> =
        if (Files.notExists(file.toPath())) linkedMapOf() else Json.decodeFromString(file.readText())

    private fun save(receipts: Map<String, Receipt>) {
        val temp = File(file.parentFile, "${file.name}.tmp")
        FileOutputStream(temp).use {
            it.write(Json.encodeToString(receipts).encodeToByteArray())
            it.fd.sync()
        }
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
    }

    override fun requestFields(fresh: Boolean): Map<String, JsonArray> {
        sent = emptySet()
        if (fresh) return emptyMap()
        val now = Instant.now()
        val pending = read().filterValues {
            it.pendingFor == app.hub.destinationKey && now < Instant.parse(it.expires)
        }.entries.take(50)
        val acks = pending.map { (id, receipt) ->
            buildJsonObject {
                put("id", id)
                put("at", receipt.at)
                put("result", receipt.result)
            }
        }
        sent = pending.map { it.key }.toSet()
        return mapOf("acks" to JsonArray(acks))
    }

    override suspend fun apply(response: JsonObject, fresh: Boolean) {
        val receipts = read()
        if (sent.isNotEmpty()) {
            receipts.replaceAll { id, r -> if (id in sent) r.copy(pendingFor = null) else r }
            save(receipts)
        }
        val server = response.time("server_time") ?: return
        val start = app.hub.requestStartMs
        // Charge the entire round trip to the deadline: a late reply or clock rollback
        // must never buy more time, including while waiting for the preference edit.
        fun upperNow() = maxOf(Instant.now(), server.plusMillis(SystemClock.elapsedRealtime() - start))
        val destination = app.hub.destinationKey
        for (element in response["outbox"] as? JsonArray ?: return) {
            val item = element as? JsonObject ?: continue
            val id = item.text("id")?.takeIf(validId::matches) ?: continue
            val kind = item.text("kind")
            if (kind != SettingsSetTool.NAME && kind != LayoutSetTool.NAME) continue
            val expires = item.time("expires_at") ?: continue
            if (item["not_before"] != null && item["not_before"] != JsonNull) {
                if (server < (item.time("not_before") ?: continue)) continue
            }
            val now = upperNow()
            if (now >= expires) continue
            val previous = receipts[id]
            // A crash after this durable claim leaves an uncertain outcome: fail, never retry.
            receipts[id] = Receipt(previous?.result ?: "failed", previous?.at ?: now.toString(), expires.toString(), destination)
            save(receipts)
            if (previous != null) continue
            val args = item["payload"] as? JsonObject ?: continue
            val setter = AgentHands(app, hubLive = { upperNow() < expires })
            val tool = if (kind == SettingsSetTool.NAME) {
                SettingsSetTool(app, passHeld = { PhoneTools.hands?.passHeld?.invoke() ?: false }) { setter }
            } else {
                LayoutSetTool(app) { setter }
            }
            if (upperNow() >= expires) {
                receipts[id] = receipts.getValue(id).copy(pendingFor = null)
                save(receipts)
                continue
            }
            val result = tool.call(args)
            val pending = destination.takeIf { upperNow() < expires }
            receipts[id] = Receipt(if (result.isError) "failed" else "done", Instant.now().toString(), expires.toString(), pending)
            save(receipts)
        }
    }

    private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.time(key: String) = runCatching { Instant.parse(text(key)) }.getOrNull()
}
