package com.folio.launcher.health

import android.content.Context
import android.os.SystemClock
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HeartRateVariabilityRmssdRecord
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * Reads today's and yesterday's health from Health Connect on the phone: the store the Google
 * Health app (the renamed Fitbit app) writes to on Android. Read-only, on-device: nothing read
 * here is logged or sent to telemetry; the `health` tool and the snapshot (later) return health
 * numbers and times plus an exercise session's own title and type, never notes or routes. Each
 * field is read independently; a missing permission or a failed read leaves that field null, and
 * the whole read is bounded to [TIMEOUT_MS].
 */
internal class HealthReader(private val app: Context) {
    fun available() = runCatching { HealthConnectClient.getSdkStatus(app) == SDK_AVAILABLE }.getOrDefault(false)

    data class Day(
        val sleepGranted: Boolean = false,
        val nights: Map<LocalDate, JsonObject> = emptyMap(),
        val steps: Long? = null,
        val restingHr: Int? = null,
    )

    /** Day only: one sleep range, keyed by wake date. Never update the hub snapshot or Settings summary. */
    suspend fun day(date: LocalDate, zone: ZoneId): Day = coroutineScope {
        val client = clientOrNull() ?: return@coroutineScope Day()
        val deadline = SystemClock.elapsedRealtime() + TIMEOUT_MS
        val grants = part(deadline) { client.permissionController.getGrantedPermissions() }
            ?: return@coroutineScope Day()
        val body = async {
            readDay(client, grants.intersect(setOf(PERMISSION_STEPS, PERMISSION_RESTING_HEART_RATE)), date, zone, deadline)
        }
        val sleepGranted = PERMISSION_SLEEP in grants
        val nights = if (!sleepGranted) null else part(deadline) {
            val sessions = client.readRecords(ReadRecordsRequest(
                recordType = SleepSessionRecord::class,
                timeRangeFilter = TimeRangeFilter.between(
                    date.minusDays(14).atTime(18, 0).atZone(zone).toInstant(),
                    date.atTime(14, 0).atZone(zone).toInstant(),
                ),
            )).records
            (0L..13L).mapNotNull { offset ->
                val wakeDate = date.minusDays(offset)
                mainSleep(sessions, wakeDate, zone)?.let { wakeDate to it }
            }.toMap()
        }
        val today = body.await()
        Day(sleepGranted, nights.orEmpty(), (today["steps"] as? JsonPrimitive)?.content?.toLongOrNull(),
            (today["resting_hr"] as? JsonPrimitive)?.content?.toIntOrNull())
    }

    /** The last read's numbers for Settings › Health, or null before the first read. */
    @Volatile
    var lastSummary: HealthSummary? = null
        private set

    /**
     * Availability from Health Connect itself (`SDK_AVAILABLE`, `SDK_UNAVAILABLE` or
     * `SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED`), the granted permission set, whether background
     * reading is offered on this phone, and the last read's summary.
     */
    suspend fun status(): HealthStatus {
        val availability = runCatching { HealthConnectClient.getSdkStatus(app) }
            .getOrDefault(HealthConnectClient.SDK_UNAVAILABLE)
        val client = clientOrNull()
        val granted = if (client == null) {
            emptySet()
        } else {
            withTimeoutOrNull(STATUS_TIMEOUT_MS) {
                try {
                    client.permissionController.getGrantedPermissions()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    emptySet()
                }
            } ?: emptySet()
        }
        val backgroundSupported = client != null && runCatching {
            client.features.getFeatureStatus(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_IN_BACKGROUND) ==
                HealthConnectFeatures.FEATURE_STATUS_AVAILABLE
        }.getOrDefault(false)
        return HealthStatus(
            availability = availability,
            granted = granted,
            backgroundSupported = backgroundSupported,
            lastSummary = lastSummary,
        )
    }

    /**
     * The contract's `health` object for today and yesterday (local time):
     * `{"read_at": "...", "days": [{"date": "...", "steps": ..., ...}]}`.
     * Any field unavailable, unpermitted or failed is null.
     */
    suspend fun read(nowMs: Long): JsonObject {
        val zone = ZoneId.systemDefault()
        val now = Instant.ofEpochMilli(nowMs).atZone(zone).truncatedTo(ChronoUnit.SECONDS)
        val dates = listOf(now.toLocalDate(), now.toLocalDate().minusDays(1))
        val client = clientOrNull()
        if (client == null) {
            val days = dates.map { date -> emptyDay(date) }
            return healthJson(now, days)
        }
        val deadline = SystemClock.elapsedRealtime() + TIMEOUT_MS
        val granted = part(deadline) { client.permissionController.getGrantedPermissions() } ?: emptySet()
        val days = coroutineScope {
            dates.map { date -> async { readDay(client, granted, date, zone, deadline) } }.awaitAll()
        }
        remember(nowMs, days.firstOrNull())
        return healthJson(now, days)
    }

    private suspend fun readDay(
        client: HealthConnectClient,
        granted: Set<String>,
        date: LocalDate,
        zone: ZoneId,
        deadline: Long,
    ): JsonObject = coroutineScope {
        val start = date.atStartOfDay(zone).toInstant()
        val end = date.plusDays(1).atStartOfDay(zone).toInstant()

        val steps = async {
            if (!granted.contains(PERMISSION_STEPS)) return@async null
            part(deadline) {
                val result = client.aggregate(
                    AggregateRequest(
                        metrics = setOf(StepsRecord.COUNT_TOTAL),
                        timeRangeFilter = TimeRangeFilter.between(start, end),
                    ),
                )
                result[StepsRecord.COUNT_TOTAL]
            }
        }
        val activeKcal = async {
            if (!granted.contains(PERMISSION_ACTIVE_CALORIES)) return@async null
            part(deadline) {
                val result = client.aggregate(
                    AggregateRequest(
                        metrics = setOf(ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL),
                        timeRangeFilter = TimeRangeFilter.between(start, end),
                    ),
                )
                result[ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL]?.inKilocalories?.roundToInt()
            }
        }
        val restingHr = async {
            if (!granted.contains(PERMISSION_RESTING_HEART_RATE)) return@async null
            part(deadline) {
                val response = client.readRecords(
                    ReadRecordsRequest(
                        recordType = RestingHeartRateRecord::class,
                        timeRangeFilter = TimeRangeFilter.between(start, end),
                    ),
                )
                response.records.maxByOrNull { it.time }?.beatsPerMinute?.toInt()
            }
        }
        val hrvMs = async {
            if (!granted.contains(PERMISSION_HEART_RATE_VARIABILITY)) return@async null
            part(deadline) {
                val response = client.readRecords(
                    ReadRecordsRequest(
                        recordType = HeartRateVariabilityRmssdRecord::class,
                        timeRangeFilter = TimeRangeFilter.between(start, end),
                    ),
                )
                val values = response.records.map { it.heartRateVariabilityMillis }
                if (values.isEmpty()) null else values.average().roundToInt()
            }
        }
        val sleep = async {
            if (!granted.contains(PERMISSION_SLEEP)) return@async null
            part(deadline) { readMainSleep(client, date, zone) }
        }
        val exercise = async {
            if (!granted.contains(PERMISSION_EXERCISE)) return@async null
            part(deadline) { readExercise(client, start, end, zone) }
        }

        val day = buildJsonObject {
            put("date", date.toString())
            putValue("steps", steps.await())
            putValue("active_kcal", activeKcal.await())
            putValue("resting_hr", restingHr.await())
            putValue("hrv_ms", hrvMs.await())
            putElement("sleep", sleep.await())
            putElement("exercise", exercise.await())
        }
        day
    }

    suspend fun sleepEnd(date: LocalDate, zone: ZoneId): Instant? =
        part(SystemClock.elapsedRealtime() + 3000) {
            val client = clientOrNull() ?: return@part null
            if (PERMISSION_SLEEP !in client.permissionController.getGrantedPermissions()) return@part null
            val sleep = readMainSleep(client, date, zone)
            (sleep?.get("end") as? JsonPrimitive)?.content?.let(Instant::parse)
        }

    /** Longest sleep session ending 03:00–13:00 local on [date], with its stages summed. */
    private suspend fun readMainSleep(client: HealthConnectClient, date: LocalDate, zone: ZoneId): JsonObject? {
        val windowStart = date.minusDays(1).atTime(LocalTime.of(18, 0)).atZone(zone).toInstant()
        val windowEnd = date.atTime(LocalTime.of(14, 0)).atZone(zone).toInstant()
        val response = client.readRecords(
            ReadRecordsRequest(
                recordType = SleepSessionRecord::class,
                timeRangeFilter = TimeRangeFilter.between(windowStart, windowEnd),
            ),
        )
        return mainSleep(response.records, date, zone)
    }

    private fun mainSleep(sessions: List<SleepSessionRecord>, date: LocalDate, zone: ZoneId): JsonObject? {
        val early = LocalTime.of(3, 0)
        val late = LocalTime.of(13, 0)
        val main = sessions
            .filter { session ->
                val end = session.endTime.atZone(zone)
                end.toLocalDate() == date &&
                    !end.toLocalTime().isBefore(early) &&
                    !end.toLocalTime().isAfter(late)
            }
            .maxByOrNull { Duration.between(it.startTime, it.endTime).toMillis() }
            ?: return null
        val minutes = Duration.between(main.startTime, main.endTime).toMinutes().toInt().coerceAtLeast(0)
        val hasStages = main.stages.isNotEmpty()
        val deep = if (hasStages) stageMinutes(main, SleepSessionRecord.STAGE_TYPE_DEEP) else null
        val rem = if (hasStages) stageMinutes(main, SleepSessionRecord.STAGE_TYPE_REM) else null
        val light = if (hasStages) stageMinutes(main, SleepSessionRecord.STAGE_TYPE_LIGHT) else null
        val awake = if (hasStages) {
            stageMinutes(
                main,
                SleepSessionRecord.STAGE_TYPE_AWAKE,
                SleepSessionRecord.STAGE_TYPE_AWAKE_IN_BED,
            )
        } else {
            null
        }
        return buildJsonObject {
            put("start", iso(main.startTime, zone))
            put("end", iso(main.endTime, zone))
            put("minutes", minutes)
            putValue("deep_min", deep)
            putValue("rem_min", rem)
            putValue("light_min", light)
            putValue("awake_min", awake)
        }
    }

    private fun stageMinutes(session: SleepSessionRecord, vararg stages: Int): Int {
        val millis = session.stages
            .filter { it.stage in stages }
            .sumOf { Duration.between(it.startTime, it.endTime).toMillis() }
        return (millis / 60_000.0).roundToInt().coerceAtLeast(0)
    }

    private suspend fun readExercise(
        client: HealthConnectClient,
        start: Instant,
        end: Instant,
        zone: ZoneId,
    ): kotlinx.serialization.json.JsonArray {
        val response = client.readRecords(
            ReadRecordsRequest(
                recordType = ExerciseSessionRecord::class,
                timeRangeFilter = TimeRangeFilter.between(start, end),
            ),
        )
        val items = response.records
            .filter { it.startTime < end && it.endTime > start }
            .sortedBy { it.startTime }
            .map { session ->
                buildJsonObject {
                    val title = session.title?.trim()?.takeIf { it.isNotEmpty() }
                    if (title != null) put("title", title) else put("title", JsonNull)
                    put("type", exerciseTypeName(session.exerciseType))
                    put("start", iso(session.startTime, zone))
                    put("end", iso(session.endTime, zone))
                }
            }
        return kotlinx.serialization.json.JsonArray(items)
    }

    private fun exerciseTypeName(type: Int): String = when (type) {
        ExerciseSessionRecord.EXERCISE_TYPE_BADMINTON -> "badminton"
        ExerciseSessionRecord.EXERCISE_TYPE_BASEBALL -> "baseball"
        ExerciseSessionRecord.EXERCISE_TYPE_BASKETBALL -> "basketball"
        ExerciseSessionRecord.EXERCISE_TYPE_BIKING -> "biking"
        ExerciseSessionRecord.EXERCISE_TYPE_BIKING_STATIONARY -> "biking_stationary"
        ExerciseSessionRecord.EXERCISE_TYPE_BOOT_CAMP -> "boot_camp"
        ExerciseSessionRecord.EXERCISE_TYPE_BOXING -> "boxing"
        ExerciseSessionRecord.EXERCISE_TYPE_CALISTHENICS -> "calisthenics"
        ExerciseSessionRecord.EXERCISE_TYPE_CRICKET -> "cricket"
        ExerciseSessionRecord.EXERCISE_TYPE_DANCING -> "dancing"
        ExerciseSessionRecord.EXERCISE_TYPE_ELLIPTICAL -> "elliptical"
        ExerciseSessionRecord.EXERCISE_TYPE_EXERCISE_CLASS -> "exercise_class"
        ExerciseSessionRecord.EXERCISE_TYPE_FENCING -> "fencing"
        ExerciseSessionRecord.EXERCISE_TYPE_FOOTBALL_AMERICAN -> "football_american"
        ExerciseSessionRecord.EXERCISE_TYPE_FOOTBALL_AUSTRALIAN -> "football_australian"
        ExerciseSessionRecord.EXERCISE_TYPE_FRISBEE_DISC -> "frisbee_disc"
        ExerciseSessionRecord.EXERCISE_TYPE_GOLF -> "golf"
        ExerciseSessionRecord.EXERCISE_TYPE_GUIDED_BREATHING -> "guided_breathing"
        ExerciseSessionRecord.EXERCISE_TYPE_GYMNASTICS -> "gymnastics"
        ExerciseSessionRecord.EXERCISE_TYPE_HANDBALL -> "handball"
        ExerciseSessionRecord.EXERCISE_TYPE_HIGH_INTENSITY_INTERVAL_TRAINING -> "high_intensity_interval_training"
        ExerciseSessionRecord.EXERCISE_TYPE_HIKING -> "hiking"
        ExerciseSessionRecord.EXERCISE_TYPE_ICE_HOCKEY -> "ice_hockey"
        ExerciseSessionRecord.EXERCISE_TYPE_ICE_SKATING -> "ice_skating"
        ExerciseSessionRecord.EXERCISE_TYPE_MARTIAL_ARTS -> "martial_arts"
        ExerciseSessionRecord.EXERCISE_TYPE_PADDLING -> "paddling"
        ExerciseSessionRecord.EXERCISE_TYPE_PARAGLIDING -> "paragliding"
        ExerciseSessionRecord.EXERCISE_TYPE_PILATES -> "pilates"
        ExerciseSessionRecord.EXERCISE_TYPE_RACQUETBALL -> "racquetball"
        ExerciseSessionRecord.EXERCISE_TYPE_ROCK_CLIMBING -> "rock_climbing"
        ExerciseSessionRecord.EXERCISE_TYPE_ROLLER_HOCKEY -> "roller_hockey"
        ExerciseSessionRecord.EXERCISE_TYPE_ROWING -> "rowing"
        ExerciseSessionRecord.EXERCISE_TYPE_ROWING_MACHINE -> "rowing_machine"
        ExerciseSessionRecord.EXERCISE_TYPE_RUGBY -> "rugby"
        ExerciseSessionRecord.EXERCISE_TYPE_RUNNING -> "running"
        ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL -> "running_treadmill"
        ExerciseSessionRecord.EXERCISE_TYPE_SAILING -> "sailing"
        ExerciseSessionRecord.EXERCISE_TYPE_SCUBA_DIVING -> "scuba_diving"
        ExerciseSessionRecord.EXERCISE_TYPE_SKATING -> "skating"
        ExerciseSessionRecord.EXERCISE_TYPE_SKIING -> "skiing"
        ExerciseSessionRecord.EXERCISE_TYPE_SNOWBOARDING -> "snowboarding"
        ExerciseSessionRecord.EXERCISE_TYPE_SNOWSHOEING -> "snowshoeing"
        ExerciseSessionRecord.EXERCISE_TYPE_SOCCER -> "soccer"
        ExerciseSessionRecord.EXERCISE_TYPE_SOFTBALL -> "softball"
        ExerciseSessionRecord.EXERCISE_TYPE_SQUASH -> "squash"
        ExerciseSessionRecord.EXERCISE_TYPE_STAIR_CLIMBING -> "stair_climbing"
        ExerciseSessionRecord.EXERCISE_TYPE_STAIR_CLIMBING_MACHINE -> "stair_climbing_machine"
        ExerciseSessionRecord.EXERCISE_TYPE_STRENGTH_TRAINING -> "strength_training"
        ExerciseSessionRecord.EXERCISE_TYPE_STRETCHING -> "stretching"
        ExerciseSessionRecord.EXERCISE_TYPE_SURFING -> "surfing"
        ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_OPEN_WATER -> "swimming_open_water"
        ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL -> "swimming_pool"
        ExerciseSessionRecord.EXERCISE_TYPE_TABLE_TENNIS -> "table_tennis"
        ExerciseSessionRecord.EXERCISE_TYPE_TENNIS -> "tennis"
        ExerciseSessionRecord.EXERCISE_TYPE_VOLLEYBALL -> "volleyball"
        ExerciseSessionRecord.EXERCISE_TYPE_WALKING -> "walking"
        ExerciseSessionRecord.EXERCISE_TYPE_WATER_POLO -> "water_polo"
        ExerciseSessionRecord.EXERCISE_TYPE_WEIGHTLIFTING -> "weightlifting"
        ExerciseSessionRecord.EXERCISE_TYPE_WHEELCHAIR -> "wheelchair"
        ExerciseSessionRecord.EXERCISE_TYPE_YOGA -> "yoga"
        else -> "other_workout"
    }

    private fun emptyDay(date: LocalDate): JsonObject = buildJsonObject {
        put("date", date.toString())
        putValue("steps", null)
        putValue("active_kcal", null)
        putValue("resting_hr", null)
        putValue("hrv_ms", null)
        putElement("sleep", null)
        putElement("exercise", null)
    }

    private fun healthJson(now: ZonedDateTime, days: List<JsonObject>): JsonObject = buildJsonObject {
        put("read_at", now.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
        putJsonArray("days") { days.forEach { add(it) } }
    }

    private fun remember(nowMs: Long, today: JsonObject?) {
        if (today == null) return
        // The summary is numbers only: no exercise titles or times beyond the read at.
        fun long(key: String): Long? {
            val value = today[key] as? JsonPrimitive ?: return null
            if (value.isString) return null
            return value.content.toLongOrNull()
        }
        val sleepMinutes = (today["sleep"] as? JsonObject)
            ?.let { (it["minutes"] as? JsonPrimitive)?.content?.toIntOrNull() }
        val exerciseCount = (today["exercise"] as? kotlinx.serialization.json.JsonArray)?.size
        lastSummary = HealthSummary(
            readAtMs = nowMs,
            steps = long("steps"),
            activeKcal = long("active_kcal")?.toInt(),
            restingHr = long("resting_hr")?.toInt(),
            hrvMs = long("hrv_ms")?.toInt(),
            sleepMinutes = sleepMinutes,
            exerciseCount = exerciseCount,
        )
    }

    private fun clientOrNull(): HealthConnectClient? = try {
        if (HealthConnectClient.getSdkStatus(app) == HealthConnectClient.SDK_AVAILABLE) {
            HealthConnectClient.getOrCreate(app)
        } else {
            null
        }
    } catch (e: Exception) {
        null
    }

    private suspend fun <T> part(deadlineMs: Long, block: suspend () -> T): T? {
        val remaining = deadlineMs - SystemClock.elapsedRealtime()
        if (remaining <= 0) return null
        return withTimeoutOrNull(remaining) {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
        }
    }

    private fun iso(instant: Instant, zone: ZoneId): String =
        instant.atZone(zone).truncatedTo(ChronoUnit.SECONDS).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

    private fun JsonObjectBuilder.putValue(key: String, value: Number?) {
        put(key, if (value == null) JsonNull else JsonPrimitive(value))
    }

    private fun JsonObjectBuilder.putElement(key: String, value: kotlinx.serialization.json.JsonElement?) {
        put(key, value ?: JsonNull)
    }

    internal companion object {
        const val TIMEOUT_MS = 8_000L
        private const val STATUS_TIMEOUT_MS = 3_000L

        val PERMISSION_STEPS: String = HealthPermission.getReadPermission(StepsRecord::class)
        val PERMISSION_SLEEP: String = HealthPermission.getReadPermission(SleepSessionRecord::class)
        val PERMISSION_HEART_RATE: String = HealthPermission.getReadPermission(HeartRateRecord::class)
        val PERMISSION_RESTING_HEART_RATE: String = HealthPermission.getReadPermission(RestingHeartRateRecord::class)
        val PERMISSION_HEART_RATE_VARIABILITY: String =
            HealthPermission.getReadPermission(HeartRateVariabilityRmssdRecord::class)
        val PERMISSION_EXERCISE: String = HealthPermission.getReadPermission(ExerciseSessionRecord::class)
        val PERMISSION_ACTIVE_CALORIES: String =
            HealthPermission.getReadPermission(ActiveCaloriesBurnedRecord::class)
        const val BACKGROUND_PERMISSION = HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND

        /** Every Health Connect read permission the reader asks for, including background reads. */
        val PERMISSIONS: List<String> = listOf(
            PERMISSION_STEPS,
            PERMISSION_SLEEP,
            PERMISSION_HEART_RATE,
            PERMISSION_RESTING_HEART_RATE,
            PERMISSION_HEART_RATE_VARIABILITY,
            PERMISSION_EXERCISE,
            PERMISSION_ACTIVE_CALORIES,
            BACKGROUND_PERMISSION,
        )
        const val SDK_AVAILABLE = HealthConnectClient.SDK_AVAILABLE
        const val SDK_UNAVAILABLE = HealthConnectClient.SDK_UNAVAILABLE
        const val SDK_UPDATE_REQUIRED = HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED
    }
}

/** Settings › Health: availability, grants and whether background reading is offered. */
internal data class HealthStatus(
    val availability: Int,
    val granted: Set<String>,
    val backgroundSupported: Boolean,
    val lastSummary: HealthSummary?,
)

/** Numbers only, for Settings › Health's "last read" line. */
internal data class HealthSummary(
    val readAtMs: Long,
    val steps: Long?,
    val activeKcal: Int?,
    val restingHr: Int?,
    val hrvMs: Int?,
    val sleepMinutes: Int?,
    val exerciseCount: Int?,
)
