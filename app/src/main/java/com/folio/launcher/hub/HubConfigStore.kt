package com.folio.launcher.hub

import android.content.Context
import android.util.AtomicFile
import androidx.core.util.writeBytes
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@Serializable
internal data class HubConfig(
    val version: String,
    val tz: String,
    val places: List<Place> = emptyList(),
    val profiles: List<Profile> = emptyList(),
    val routine: Routine? = null,
    val pages: Pages? = null,
) {
    @Serializable
    data class Place(
        val id: String, val name: String,
        val lat: Double? = null, val lon: Double? = null,
        @SerialName("radius_m") val radiusM: Int? = null,
    )

    @Serializable
    data class Profile(
        val place: String? = null, val ringer: String,
        @SerialName("ring_volume_max_pct") val ringVolumeMaxPct: Int? = null,
        @SerialName("first_right_page") val firstRightPage: String? = null,
    )

    @Serializable
    data class Routine(
        @SerialName("bed_by") val bedBy: String,
        @SerialName("wake_window") val wakeWindow: List<String>,
        val items: List<Item>,
    )

    @Serializable
    data class Item(
        val id: String, val label: String, val at: String? = null,
        @SerialName("after_wake_min") val afterWakeMin: Int? = null,
        val days: List<Int>, val notify: Boolean,
    )

    @Serializable
    data class Pages(val order: List<String>)
}

internal class HubConfigStore(context: Context) {
    private val file = AtomicFile(File(context.filesDir, "hub_config.json"))
    private val json = Json { ignoreUnknownKeys = true }
    private fun parse(raw: String) = runCatching {
        json.decodeFromString<HubConfig>(raw).takeIf { it.version.isNotBlank() }
    }.getOrNull()

    private val current = MutableStateFlow(runCatching { parse(file.readFully().decodeToString()) }.getOrNull())
    val state: StateFlow<HubConfig?> = current.asStateFlow()

    fun clear() {
        current.value = null
        file.delete()
    }

    fun replace(config: JsonObject) {
        val raw = config.toString()
        val parsed = parse(raw) ?: return
        file.writeBytes(raw.encodeToByteArray())
        current.value = parsed
    }
}

internal class ConfigPart(private val store: HubConfigStore) : HubSyncPart {
    override val name = "config"
    override fun requestFields(fresh: Boolean) =
        mapOf("config_version" to JsonPrimitive(if (fresh) null else store.state.value?.version))

    override suspend fun apply(response: JsonObject, fresh: Boolean) {
        if (fresh) store.clear()
        (response["config"] as? JsonObject)?.let(store::replace)
    }
}
