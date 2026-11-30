package com.folio.launcher.update

import android.annotation.SuppressLint
import android.content.Context
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * The updater's few values, in their own SharedPreferences, written whole with `commit()` so the
 * bare home can read them without DataStore and so an install that kills the process finds them on
 * disk (contract 1: modes and this state never go in `PrefsStore`). Every write is one snapshot and
 * its result is checked; a storage that refuses it leaves the previous one.
 */
internal data class UpdateSnapshot(
    val mode: UpdateMode = UpdateMode.Off,
    /** Epoch day of the last check that landed or failed; [NO_DAY] before any. */
    val checkedDay: Int = NO_DAY,
    /** The newest release tag's version, "" before any check. */
    val latestVersion: String = "",
    /** The verified download waiting to install, "" when there is none. */
    val candidateVersion: String = "",
    val candidateReady: Boolean = false,
    /** The candidate's `sha256:<hex>` from the release, re-checked before an install. */
    val candidateDigest: String = "",
    /** The candidate's own versionCode from its archive, 0 when unknown (rule 6's attempt key). */
    val candidateCode: Int = 0,
    /** Wall time this device first saw each tag ("2.5.6" -> ms), the start of rule 6's 6 h. */
    val firstSeen: Map<String, Long> = emptyMap(),
    /** The tag whose download didn't check out, and the day that happened, so it isn't retried. */
    val failedTag: String = "",
    val failedDay: Int = NO_DAY,
    /** "check", "download", "install" or "" (none): what the row is showing as failed. */
    val failedKind: String = "",
    val failedText: String = "",
    /** The versionCode the system was asked for, and the one installed when it was asked. */
    val attemptedCode: Int = 0,
    val attemptedFromCode: Int = 0,
    /** The versionCode an automatic attempt was ever committed for (rule 6); kept for good. */
    val autoAttemptCode: Int = 0,
    /** When the last pre-install ask to GitHub failed, 0 when none: the 60 min back-off's start. */
    val autoAskFailedMs: Long = 0L,
    /** The PackageInstaller session in flight, -1 when none: housekeeping leaves it alone. */
    val sessionId: Int = -1,
) {
    companion object {
        const val NO_DAY = Int.MIN_VALUE
    }
}

internal class UpdateStore(context: Context) {
    private val prefs = (context.applicationContext ?: context)
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun read(): UpdateSnapshot = UpdateSnapshot(
        mode = readMode(),
        checkedDay = prefs.getInt(KEY_CHECKED_DAY, UpdateSnapshot.NO_DAY),
        latestVersion = prefs.getString(KEY_LATEST, "").orEmpty(),
        candidateVersion = prefs.getString(KEY_CANDIDATE, "").orEmpty(),
        candidateReady = prefs.getBoolean(KEY_READY, false),
        candidateDigest = prefs.getString(KEY_DIGEST, "").orEmpty(),
        candidateCode = prefs.getInt(KEY_CANDIDATE_CODE, 0),
        firstSeen = readFirstSeen(),
        failedTag = prefs.getString(KEY_FAILED_TAG, "").orEmpty(),
        failedDay = prefs.getInt(KEY_FAILED_DAY, UpdateSnapshot.NO_DAY),
        failedKind = prefs.getString(KEY_FAILED_KIND, "").orEmpty(),
        failedText = prefs.getString(KEY_FAILED_TEXT, "").orEmpty(),
        attemptedCode = prefs.getInt(KEY_ATTEMPTED, 0),
        attemptedFromCode = prefs.getInt(KEY_ATTEMPTED_FROM, 0),
        autoAttemptCode = prefs.getInt(KEY_AUTO_ATTEMPTED, 0),
        autoAskFailedMs = prefs.getLong(KEY_AUTO_ASK_FAILED, 0L),
        sessionId = prefs.getInt(KEY_SESSION, -1),
    )

    // commit(), not apply(): an install kills this process, so the next start must find these.
    @SuppressLint("ApplySharedPref", "UseKtx")
    fun write(snapshot: UpdateSnapshot): Boolean = prefs.edit()
        .putString(KEY_MODE, snapshot.mode.name)
        .putInt(KEY_CHECKED_DAY, snapshot.checkedDay)
        .putString(KEY_LATEST, snapshot.latestVersion)
        .putString(KEY_CANDIDATE, snapshot.candidateVersion)
        .putBoolean(KEY_READY, snapshot.candidateReady)
        .putString(KEY_DIGEST, snapshot.candidateDigest)
        .putInt(KEY_CANDIDATE_CODE, snapshot.candidateCode)
        .putString(KEY_FIRST_SEEN, FIRST_SEEN.encodeToString(FIRST_SEEN_SERIALIZER, snapshot.firstSeen))
        .putString(KEY_FAILED_TAG, snapshot.failedTag)
        .putInt(KEY_FAILED_DAY, snapshot.failedDay)
        .putString(KEY_FAILED_KIND, snapshot.failedKind)
        .putString(KEY_FAILED_TEXT, snapshot.failedText)
        .putInt(KEY_ATTEMPTED, snapshot.attemptedCode)
        .putInt(KEY_ATTEMPTED_FROM, snapshot.attemptedFromCode)
        .putInt(KEY_AUTO_ATTEMPTED, snapshot.autoAttemptCode)
        .putLong(KEY_AUTO_ASK_FAILED, snapshot.autoAskFailedMs)
        .putInt(KEY_SESSION, snapshot.sessionId)
        .commit()

    /** The tag ages are a small map; a value that can't be read is no sighting at all. */
    private fun readFirstSeen(): Map<String, Long> = try {
        FIRST_SEEN.decodeFromString(FIRST_SEEN_SERIALIZER, prefs.getString(KEY_FIRST_SEEN, "{}").orEmpty())
    } catch (e: Exception) {
        emptyMap()
    }

    private fun readMode(): UpdateMode {
        val name = prefs.getString(KEY_MODE, UpdateMode.Off.name).orEmpty()
        return UpdateMode.entries.firstOrNull { it.name == name } ?: UpdateMode.Off
    }

    private companion object {
        const val PREFS = "folio_update"
        const val KEY_MODE = "mode"
        const val KEY_CHECKED_DAY = "checked_day"
        const val KEY_LATEST = "latest"
        const val KEY_CANDIDATE = "candidate"
        const val KEY_READY = "candidate_ready"
        const val KEY_DIGEST = "candidate_digest"
        const val KEY_CANDIDATE_CODE = "candidate_code"
        const val KEY_FIRST_SEEN = "first_seen"
        const val KEY_FAILED_TAG = "failed_tag"
        const val KEY_FAILED_DAY = "failed_day"
        const val KEY_FAILED_KIND = "failed_kind"
        const val KEY_FAILED_TEXT = "failed_text"
        const val KEY_ATTEMPTED = "attempted_code"
        const val KEY_ATTEMPTED_FROM = "attempted_from_code"
        const val KEY_AUTO_ATTEMPTED = "auto_attempted_code"
        const val KEY_AUTO_ASK_FAILED = "auto_ask_failed_ms"
        const val KEY_SESSION = "session_id"

        /** A compile-time serializer: a reflective lookup would need new keep rules in R8. */
        val FIRST_SEEN = Json { ignoreUnknownKeys = true }
        val FIRST_SEEN_SERIALIZER = MapSerializer(String.serializer(), Long.serializer())
    }
}
