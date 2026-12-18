# Opagent — Health Connect

Opagent reads the owner's sleep, steps, heart and workouts from Health Connect on the phone —
where the Google Health app (the renamed Fitbit app) writes on Android. Reads are on-device:
nothing read is logged or sent to telemetry, and only readings, times and an exercise session's
own title and type leave the phone, to the owner's own hub and the agents the owner has allowed.
Notes and routes are never read.

## Permission and manifest

Gym asks separately for `WRITE_EXERCISE` at the first confirmed Finish. With permission,
`health/GymHealth.kt` saves a strength session (start and end, keyed by workout id).
Declining skips this copy; the workout still goes through the hub queue.

- `health/HealthReader.kt` asks Health Connect for `READ_STEPS`, `READ_SLEEP`, `READ_HEART_RATE`,
  `READ_RESTING_HEART_RATE`, `READ_HEART_RATE_VARIABILITY`, `READ_EXERCISE`,
  `READ_ACTIVE_CALORIES_BURNED` and `READ_HEALTH_DATA_IN_BACKGROUND`. All are declared in the
  manifest; Health Connect's own permission screen grants them (not Android's runtime dialog), so
  they are not in the phone-tool runtime-permission flow.
- The manifest declares `<queries>` for `com.google.android.apps.healthdata` (Health Connect is an
  app on Android 13 and lower; from Android 14 it is a framework module).
- `health/HealthRationaleActivity.kt` is the exported plain-text rationale: it handles
  `androidx.health.ACTION_SHOW_PERMISSIONS_RATIONALE` (Android 13 and lower) and is the target of
  the `VIEW_PERMISSION_USAGE` activity-alias with category `HEALTH_PERMISSIONS` and permission
  `START_VIEW_PERMISSION_USAGE` (Android 14+). It says what is read and that it goes only to the
  owner's own hub and allowed agents.
- Background reading is checked with `HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_IN_BACKGROUND`;
  the reader still works with partial grants and only the fields it can read.

## Reader

`health/HealthReader.kt` (`FolioApp.healthReader`):

- `status()` — `HealthConnectClient.getSdkStatus`, granted permissions, whether background reading
  is offered on this phone, and the last read's summary.
- `read(nowMs)` — the hub contract's `health` object for today and yesterday in local time:
  `read_at` and `days[]` with `date`, `steps`, `active_kcal` (aggregate), `resting_hr` (latest that
  day), `hrv_ms` (mean RMSSD), `sleep` (longest session ending 03:00–13:00 local that date, with
  start, end, minutes and deep/rem/light/awake stage minutes) and `exercise[]` (title, type, start,
  end; never notes or routes). Each field is read independently: a missing permission, absence of data or a failed call
  leaves that field null. The whole read is bounded to 8 seconds.
- No real names, hostnames or tokens appear in code, docs or comments; Health Connect data is
  never logged.

## Settings › Health

Settings › Health shows Health Connect's availability, **Connect** (opens Health Connect's own
permission screen), a ✓/✗ per read type and for background reading, and the last read's numbers
only (**Read now** refreshes it). The main Settings row sits under PHONE.

## Phone tool

`phone/HealthTool.kt` is the `health` tool (read-only, on by default, no Android runtime permission
of its own): it calls the reader and returns the same JSON object as the snapshot's `health`
field. Tool results never reach logs, telemetry or prefs.
