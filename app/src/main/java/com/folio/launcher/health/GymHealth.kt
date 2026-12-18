package com.folio.launcher.health

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.edit
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.metadata.Metadata
import com.folio.launcher.gym.Workout
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.*

private val permission = HealthPermission.getWritePermission(ExerciseSessionRecord::class)
private val writes = CoroutineScope(SupervisorJob() + Dispatchers.IO)

@Composable
internal fun rememberGymFinish(): (Workout) -> Unit {
    val app = LocalContext.current.applicationContext
    var id by rememberSaveable { mutableStateOf("") }
    var start by rememberSaveable { mutableLongStateOf(0) }
    var end by rememberSaveable { mutableLongStateOf(0) }
    val request = rememberLauncherForActivityResult(PermissionController.createRequestPermissionResultContract()) {
        if (permission in it && id.isNotEmpty()) write(app, id, start, end)
        id = ""
    }
    return { workout ->
        if (HealthConnectClient.getSdkStatus(app) == HealthConnectClient.SDK_AVAILABLE) {
            val prefs = app.getSharedPreferences("gym", Context.MODE_PRIVATE)
            id = workout.id
            start = Instant.parse(workout.started_at).toEpochMilli()
            end = System.currentTimeMillis()
            if (prefs.getBoolean("asked", false)) write(app, id, start, end)
            else runCatching {
                request.launch(setOf(permission))
                prefs.edit { putBoolean("asked", true) }
            }
        }
    }
}

private fun write(app: Context, id: String, start: Long, end: Long) = writes.launch {
    runCatching {
        val client = HealthConnectClient.getOrCreate(app)
        if (permission !in client.permissionController.getGrantedPermissions() || start >= end) return@launch
        val from = Instant.ofEpochMilli(start)
        val to = Instant.ofEpochMilli(end)
        val zone = ZoneId.systemDefault().rules
        client.insertRecords(listOf(ExerciseSessionRecord(
            startTime = from, startZoneOffset = zone.getOffset(from),
            endTime = to, endZoneOffset = zone.getOffset(to),
            exerciseType = ExerciseSessionRecord.EXERCISE_TYPE_STRENGTH_TRAINING,
            metadata = Metadata.manualEntry(clientRecordId = id),
        )))
    }
}
