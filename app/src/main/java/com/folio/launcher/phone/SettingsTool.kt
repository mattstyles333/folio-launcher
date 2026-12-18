package com.folio.launcher.phone

import android.content.Context
import com.folio.launcher.FolioApp
import com.folio.launcher.data.AiApps
import com.folio.launcher.data.Ranking
import com.folio.launcher.data.resolvedHomeStyle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Opagent's own Settings as a flat JSON object, built field by field from an explicit key list.
 * Secrets — the OpenCode address and password, the OpenRouter key and any token — are never
 * included, only booleans saying whether a server or Jev key is set. Read-only and on demand.
 */
internal class SettingsTool(
    private val app: Context,
    private val passHeld: () -> Boolean,
) : PhoneTool {
    override val name: String = "settings"
    override val title: String = "Opagent settings"
    override val description: String =
        "Reads Opagent's own settings: home style, motion speed, clock, Ask provider, updates, pass held, diagnostics, whether OpenCode, Jev and the hub are set, phone tools and which are off, pins, hidden apps and photo count. Never returns server addresses, passwords, tokens or keys."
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
            val prefs = folio.prefsStore.data.first()
            val apps = runCatching { folio.appRepository.apps.value }.getOrDefault(emptyList())
            val askProvider = runCatching {
                AiApps.resolve(prefs.aiPackage, AiApps.installed(apps))?.label.orEmpty()
            }.getOrDefault("")
            val automatic = runCatching { folio.updates.panel.value.automatic }.getOrDefault(false)
            val held = runCatching { passHeld() }.getOrDefault(false)
            val body = buildJsonObject {
                put("home_style", prefs.resolvedHomeStyle().name.lowercase())
                put("motion_speed", prefs.motionSpeed.label.lowercase())
                put("show_clock", prefs.showClock)
                put("ask_provider", askProvider)
                put("automatic_updates", automatic)
                put("pass_held", held)
                put("diagnostics", prefs.diagnostics)
                put("open_code_connected", prefs.openCodeUrl.isNotEmpty() && prefs.openCodePassword.isNotEmpty())
                put("hub_connected", prefs.hubAddress.isNotEmpty() && prefs.hubToken.isNotEmpty())
                put("jev_key_set", prefs.openRouterKey.isNotBlank())
                put("phone_tools_on", prefs.phoneToolsEnabled)
                putJsonArray("phone_tools_off") {
                    prefs.phoneToolsOff.sorted().forEach { add(JsonPrimitive(it)) }
                }
                putJsonArray("pins") {
                    Ranking.railSlots(prefs.slots).mapNotNull { it.packageName }
                        .forEach { add(JsonPrimitive(it)) }
                }
                putJsonArray("hidden_apps") {
                    prefs.hiddenPackages.forEach { add(JsonPrimitive(it)) }
                }
                put("photos_count", prefs.rollFiles.size)
            }
            PhoneToolResult(body.toString())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PhoneToolResult(UNAVAILABLE, isError = true)
        }
    }

    private companion object {
        const val UNAVAILABLE = "Opagent's settings can't be read right now."
    }
}
