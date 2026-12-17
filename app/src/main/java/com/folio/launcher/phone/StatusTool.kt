package com.folio.launcher.phone

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import com.folio.launcher.BuildConfig
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import kotlin.math.roundToInt
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * The phone's own state: local time and zone, battery, ringer, network, screen, Opagent's version,
 * phone model, Android version, font scale and dark mode. Read-only and permissionless; any field
 * the system won't give up is left out, never guessed.
 */
internal class StatusTool(private val app: Context) : PhoneTool {
    override val name: String = "status"
    override val title: String = "Phone status"
    override val description: String =
        "Reads the phone's current state: local time and time zone, battery percent and whether it is charging, ringer mode, network type, screen, Opagent version, model, Android version, font scale and dark mode."
    override val inputSchema: JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {}
        put("additionalProperties", false)
    }
    override val needs: List<String> = emptyList()

    override suspend fun call(args: JsonObject): PhoneToolResult {
        val now = runCatching {
            OffsetDateTime.now().truncatedTo(ChronoUnit.SECONDS).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        }.getOrNull()
        val zone = runCatching { ZoneId.systemDefault().id }.getOrNull()
        val battery = readBattery()
        val ringer = readRinger()
        val network = readNetwork()
        val screenOn = readScreenOn()
        val model = runCatching { Build.MODEL }.getOrNull()?.takeIf { it.isNotBlank() }
        val android = runCatching { Build.VERSION.RELEASE }.getOrNull()?.takeIf { it.isNotBlank() }
        val fontScale = runCatching {
            val scale = app.resources.configuration.fontScale
            if (scale > 0f) (scale * 100f).roundToInt() / 100.0 else null
        }.getOrNull()
        val darkMode = runCatching {
            (app.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
        }.getOrNull()

        val body = buildJsonObject {
            if (now != null) put("time", now)
            if (zone != null) put("zone", zone)
            battery?.percent?.let { put("battery_percent", it) }
            battery?.charging?.let { put("charging", it) }
            if (ringer != null) put("ringer", ringer)
            if (network != null) put("network", network)
            if (screenOn != null) put("screen_on", screenOn)
            val version = runCatching { BuildConfig.VERSION_NAME }.getOrNull()?.takeIf { it.isNotBlank() }
            if (version != null) put("app_version", version)
            if (model != null) put("model", model)
            if (android != null) put("android", android)
            if (fontScale != null) put("font_scale", fontScale)
            if (darkMode != null) put("dark_mode", darkMode)
        }
        return PhoneToolResult(body.toString())
    }

    private data class Battery(val percent: Int?, val charging: Boolean?)

    private fun readBattery(): Battery? {
        val intent = runCatching {
            app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        if (intent == null) return null

        var percent: Int? = null
        var charging: Boolean? = null
        if (intent.hasExtra(BatteryManager.EXTRA_LEVEL) && intent.hasExtra(BatteryManager.EXTRA_SCALE)) {
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 0)
            if (level >= 0 && scale > 0) {
                percent = (level * 100.0 / scale).roundToInt().coerceIn(0, 100)
            }
        }
        if (intent.hasExtra(BatteryManager.EXTRA_STATUS)) {
            charging = when (intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)) {
                BatteryManager.BATTERY_STATUS_CHARGING, BatteryManager.BATTERY_STATUS_FULL -> true
                BatteryManager.BATTERY_STATUS_DISCHARGING, BatteryManager.BATTERY_STATUS_NOT_CHARGING -> false
                else -> null
            }
        }
        if (percent == null) {
            val manager = app.getSystemService(BatteryManager::class.java)
            val capacity = runCatching { manager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) }.getOrNull()
            if (capacity != null && capacity in 0..100) percent = capacity
        }
        if (charging == null) {
            val manager = app.getSystemService(BatteryManager::class.java)
            charging = runCatching { manager?.isCharging }.getOrNull()
        }
        return Battery(percent, charging)
    }

    private fun readRinger(): String? = runCatching {
        val audio = app.getSystemService(AudioManager::class.java) ?: return null
        when (audio.ringerMode) {
            AudioManager.RINGER_MODE_SILENT -> "silent"
            AudioManager.RINGER_MODE_VIBRATE -> "vibrate"
            else -> "sound"
        }
    }.getOrNull()

    private fun readNetwork(): String? = runCatching {
        val manager = app.getSystemService(ConnectivityManager::class.java) ?: return null
        val active = manager.activeNetwork ?: return "none"
        val capabilities = manager.getNetworkCapabilities(active) ?: return "none"
        when {
            !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) -> "none"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            else -> "other"
        }
    }.getOrNull()

    private fun readScreenOn(): Boolean? = runCatching {
        app.getSystemService(PowerManager::class.java)?.isInteractive
    }.getOrNull()
}
