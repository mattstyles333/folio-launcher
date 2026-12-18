package com.folio.launcher.phone

import android.content.Context
import com.folio.launcher.FolioApp
import com.folio.launcher.data.AiApps
import com.folio.launcher.data.HomeStyle
import com.folio.launcher.data.MotionSpeed
import com.folio.launcher.data.resolvedHomeStyle
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Changes one allowlisted Opagent setting through the ViewModel's own setters, logs the change for
 * Settings to show and undo, and returns what was accepted. One key per call; every key is its own
 * branch with no pref-name passthrough.
 */
internal class SettingsSetTool(
    private val app: Context,
    private val passHeld: () -> Boolean = { false },
    private val hands: () -> AgentHands? = { PhoneTools.hands },
) : PhoneTool {
    override val name: String = NAME
    override val title: String = "Settings: change"
    override val description: String =
        "Changes the owner's launcher. Use only when he asked for the change or it clearly helps him; every change is shown to him and can be undone. Sets one Opagent setting: home_style (print or sessions), motion_speed (calm, normal or lively), show_clock (boolean), ask_provider (an installed Ask provider's name) or pass_held (boolean)."
    override val inputSchema: JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("key") {
                put("type", "string")
                put("enum", buildJsonArray { ALLOWED_KEYS.forEach { add(JsonPrimitive(it)) } })
                put("description", "One allowlisted setting key.")
            }
            putJsonObject("value") {
                put("description", "The new value: a boolean for show_clock and pass_held, a string for the rest.")
                putJsonArray("anyOf") {
                    add(buildJsonObject { put("type", "string") })
                    add(buildJsonObject { put("type", "boolean") })
                }
            }
        }
        putJsonArray("required") {
            add(JsonPrimitive("key"))
            add(JsonPrimitive("value"))
        }
        put("additionalProperties", false)
    }
    override val needs: List<String> = emptyList()

    override suspend fun call(args: JsonObject): PhoneToolResult {
        val folio = app.applicationContext as? FolioApp
            ?: return PhoneToolResult(UNAVAILABLE, isError = true)
        return try {
            val key = (args["key"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: return PhoneToolResult("Send \"key\" as a string: one of ${ALLOWED_KEYS.joinToString()}.", isError = true)
            val raw = args["value"] as? JsonPrimitive
                ?: return PhoneToolResult("Send \"value\" as a string or boolean.", isError = true)
            val stringValue = raw.takeIf { it.isString }?.content
            val boolValue = if (!raw.isString && (raw.content == "true" || raw.content == "false")) {
                raw.content.toBooleanStrict()
            } else {
                null
            }
            if (stringValue == null && boolValue == null) {
                return PhoneToolResult("Send \"value\" as a string or boolean.", isError = true)
            }

            val prefs = folio.prefsStore.data.first()
            val apps = runCatching { folio.appRepository.apps.value }.getOrDefault(emptyList())
            val installed = AiApps.installed(apps)
            val holdNow = runCatching { passHeld() }.getOrDefault(false)
            val setter = hands() ?: return PhoneToolResult(NOT_READY, isError = true)
            val store = runCatching { folio.agentChangesStore }.getOrNull()
                ?: return PhoneToolResult(UNAVAILABLE, isError = true)

            // Allowlisted keys only, by construction: each branch validates its own value and calls
            // its own setter. Never settable by any tool, now or later: the OpenCode address or
            // password, the hub address or token (hubAddress, hubToken, hubDeviceId), any key,
            // automatic_updates and anything under Updates, diagnostics, the phone-tools master
            // switch and per-tool switches, and every home-refresh field (homeRefresh, its counters
            // and timestamps): no tool may write a refresh counter.
            when (key) {
                "home_style" -> {
                    val style = when (stringValue?.trim()?.lowercase()) {
                        "print" -> HomeStyle.Print
                        "sessions" -> HomeStyle.Sessions
                        else -> return PhoneToolResult("home_style must be \"print\" or \"sessions\".", isError = true)
                    }
                    val old = prefs.resolvedHomeStyle()
                    if (old == style) {
                        return result(key, JsonPrimitive(old.name.lowercase()), JsonPrimitive(style.name.lowercase()), false)
                    }
                    if (!setter.setHomeStyle(style)) {
                        return PhoneToolResult("Connect OpenCode before switching home to Sessions.", isError = true)
                    }
                    store.append(
                        entry("home → ${style.name.lowercase()}", settingKey = key, previousString = old.name.lowercase()),
                    )
                    result(key, JsonPrimitive(old.name.lowercase()), JsonPrimitive(style.name.lowercase()), true)
                }
                "motion_speed" -> {
                    val speed = when (stringValue?.trim()?.lowercase()) {
                        "calm" -> MotionSpeed.Calm
                        "normal" -> MotionSpeed.Normal
                        "lively" -> MotionSpeed.Lively
                        else -> return PhoneToolResult("motion_speed must be \"calm\", \"normal\" or \"lively\".", isError = true)
                    }
                    val old = prefs.motionSpeed
                    if (old == speed) {
                        return result(key, JsonPrimitive(old.label.lowercase()), JsonPrimitive(speed.label.lowercase()), false)
                    }
                    setter.setMotionSpeed(speed)
                    store.append(
                        entry("motion → ${speed.label.lowercase()}", settingKey = key, previousString = old.label.lowercase()),
                    )
                    result(key, JsonPrimitive(old.label.lowercase()), JsonPrimitive(speed.label.lowercase()), true)
                }
                "show_clock" -> {
                    val show = boolValue
                        ?: return PhoneToolResult("show_clock needs true or false.", isError = true)
                    val old = prefs.showClock
                    if (old == show) {
                        return result(key, JsonPrimitive(old), JsonPrimitive(show), false)
                    }
                    setter.setShowClock(show)
                    store.append(
                        entry("clock → ${if (show) "on" else "off"}", settingKey = key, previousBool = old),
                    )
                    result(key, JsonPrimitive(old), JsonPrimitive(show), true)
                }
                "ask_provider" -> {
                    val label = stringValue?.trim()
                    val kind = installed.firstOrNull { it.label.equals(label, ignoreCase = true) }
                    if (kind == null) {
                        val names = installed.map { it.label }
                        val allowed = if (names.isEmpty()) "none installed" else names.joinToString()
                        return PhoneToolResult("ask_provider must be one of the installed Ask providers: $allowed.", isError = true)
                    }
                    val oldKind = AiApps.resolve(prefs.aiPackage, installed)
                    val oldLabel = oldKind?.label.orEmpty()
                    if (oldKind == kind) {
                        return result(key, JsonPrimitive(oldLabel), JsonPrimitive(kind.label), false)
                    }
                    if (!setter.setAskProvider(kind)) {
                        return PhoneToolResult("ask_provider must be one of the installed Ask providers: ${installed.joinToString { it.label }}.", isError = true)
                    }
                    store.append(
                        entry("ask → ${kind.label}", settingKey = key, previousString = oldLabel),
                    )
                    result(key, JsonPrimitive(oldLabel), JsonPrimitive(kind.label), true)
                }
                "pass_held" -> {
                    val hold = boolValue
                        ?: return PhoneToolResult("pass_held needs true or false.", isError = true)
                    if (holdNow == hold) {
                        return result(key, JsonPrimitive(holdNow), JsonPrimitive(hold), false)
                    }
                    setter.setPassHeld(hold)
                    store.append(
                        entry("pass hold → ${if (hold) "on" else "off"}", settingKey = key, previousBool = holdNow),
                    )
                    result(key, JsonPrimitive(holdNow), JsonPrimitive(hold), true)
                }
                else -> {
                    PhoneToolResult("That setting can't be changed. Allowed keys: ${ALLOWED_KEYS.joinToString()}.", isError = true)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PhoneToolResult(UNAVAILABLE, isError = true)
        }
    }

    private fun entry(
        line: String,
        settingKey: String,
        previousString: String? = null,
        previousBool: Boolean? = null,
    ): AgentChangeEntry = AgentChangeEntry(
        id = UUID.randomUUID().toString(),
        atMs = System.currentTimeMillis(),
        tool = NAME,
        line = if (hands()?.hubLive != null) "Hub: $line" else line,
        settingKey = settingKey,
        previousString = previousString,
        previousBool = previousBool,
    )

    private fun result(key: String, from: JsonElement, to: JsonElement, changed: Boolean): PhoneToolResult =
        PhoneToolResult(buildJsonObject {
            put("key", key)
            put("from", from)
            put("to", to)
            put("changed", changed)
        }.toString())

    companion object {
        const val NAME = "settings_set"
        private val ALLOWED_KEYS = listOf("home_style", "motion_speed", "show_clock", "ask_provider", "pass_held")
        private const val UNAVAILABLE = "Opagent's settings can't be changed right now."
        private const val NOT_READY = "Opagent's settings aren't available right now."
    }
}
