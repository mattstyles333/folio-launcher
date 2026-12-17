package com.folio.launcher.phone

import android.app.usage.UsageStatsManager
import android.content.Context
import com.folio.launcher.FolioApp
import com.folio.launcher.data.AppIndex
import com.folio.launcher.data.Ranking
import com.folio.launcher.data.RingerController
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import kotlin.math.roundToLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * The owner's apps: the four dock pins, the most-used apps from Opagent's own usage store and
 * ranking, and — only with usage access — today's foreground minutes and the last app used.
 * Read-only and on demand; labels come from Opagent's app repository, never a fresh package scan.
 */
internal class AppsTool(private val app: Context) : PhoneTool {
    override val name: String = "apps"
    override val title: String = "Apps"
    override val description: String =
        "Reads the phone's dock pins, the most-used apps with 7-day and 30-day opens, and with usage access today's foreground minutes and the last app used."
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
            val now = System.currentTimeMillis()
            val prefs = folio.prefsStore.data.first()
            val usage = folio.usageStore.data.first()
            val apps = folio.appRepository.apps.value
            val byPackage = apps.associateBy { it.packageName }
            val index = AppIndex(apps)

            val pins = Ranking.railSlots(prefs.slots).mapNotNull { slot ->
                val pkg = slot.packageName ?: return@mapNotNull null
                val label = index.find(pkg, slot.activityName)?.label ?: return@mapNotNull null
                pkg to label
            }

            val d7 = now - 7 * Ranking.DAY_MS
            val d30 = now - Ranking.USAGE_WINDOW_MS
            val launches = usage.launches
            val order = Ranking.orderDrawer(
                labeled = apps.map { it.packageName to it.label },
                rail = emptySet(),
                launches = launches,
                now = now,
            )
            val mostUsed = order.asSequence().mapNotNull { pkg ->
                val item = byPackage[pkg] ?: return@mapNotNull null
                val timestamps = launches[pkg].orEmpty()
                val opens30 = timestamps.count { it >= d30 }
                if (opens30 == 0) return@mapNotNull null
                val opens7 = timestamps.count { it >= d7 }
                val last = timestamps.filter { it >= d30 }.maxOrNull()
                buildJsonObject {
                    put("label", item.label)
                    put("package", item.packageName)
                    put("opens_7d", opens7)
                    put("opens_30d", opens30)
                    if (last != null) put("last_opened", iso(last))
                }
            }.take(MAX_MOST_USED).toList()

            val usageAccess = runCatching { RingerController.hasUsageAccess(app) }.getOrDefault(false)
            var today = emptyList<JsonObject>()
            var lastApp: Pair<String, String>? = null
            if (usageAccess) {
                val dayStart = Ranking.startOfDay(now)
                val stats = withContext(Dispatchers.IO) {
                    runCatching {
                        app.getSystemService(UsageStatsManager::class.java)
                            ?.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, dayStart, now)
                            .orEmpty()
                    }.getOrDefault(emptyList())
                }
                val foreground = HashMap<String, Long>()
                var newestAt = 0L
                for (stat in stats) {
                    val pkg = stat.packageName ?: continue
                    if (pkg == app.packageName || pkg !in byPackage) continue
                    val ms = stat.totalTimeInForeground
                    if (ms > 0L) foreground[pkg] = maxOf(foreground[pkg] ?: 0L, ms)
                    val usedAt = stat.lastTimeUsed
                    if (usedAt > newestAt) {
                        newestAt = usedAt
                        lastApp = pkg to byPackage.getValue(pkg).label
                    }
                }
                today = foreground.entries.sortedByDescending { it.value }.take(MAX_TODAY).map { (pkg, ms) ->
                    val item = byPackage.getValue(pkg)
                    buildJsonObject {
                        put("label", item.label)
                        put("package", pkg)
                        put("foreground_min", (ms / 6000.0).roundToLong() / 10.0)
                    }
                }
            }

            val body = buildJsonObject {
                putJsonArray("pins") {
                    pins.forEach { (pkg, label) ->
                        add(buildJsonObject {
                            put("label", label)
                            put("package", pkg)
                        })
                    }
                }
                putJsonArray("most_used") { mostUsed.forEach { add(it) } }
                if (usageAccess) {
                    putJsonArray("today") { today.forEach { add(it) } }
                    lastApp?.let { (pkg, label) ->
                        putJsonObject("last_app") {
                            put("label", label)
                            put("package", pkg)
                        }
                    }
                }
                put("hidden_count", prefs.hiddenPackages.distinct().size)
                put("installed_count", apps.size)
            }
            PhoneToolResult(body.toString())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PhoneToolResult(UNAVAILABLE, isError = true)
        }
    }

    private fun iso(millis: Long): String =
        OffsetDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneId.systemDefault())
            .truncatedTo(ChronoUnit.SECONDS)
            .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

    private companion object {
        const val UNAVAILABLE = "Opagent's apps can't be read right now."
        const val MAX_MOST_USED = 20
        const val MAX_TODAY = 15
    }
}
