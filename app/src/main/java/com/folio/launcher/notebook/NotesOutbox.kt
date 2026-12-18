package com.folio.launcher.notebook

import android.content.Context
import com.folio.launcher.FolioApp
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class Pending(val file: File) {
    val id = file.nameWithoutExtension
    val time: Instant = Instant.ofEpochMilli(id.split('_')[1].toLong())
    private val retry = File(file.parentFile, "$id.retry")
    private val state = runCatching { retry.readText().split(',').map(String::toLong) }.getOrNull()
    private val since = state?.getOrNull(0) ?: time.toEpochMilli()
    private val attempt = state?.getOrNull(1)?.toInt() ?: 0
    val due = state?.getOrNull(2) ?: 0
    val failed get() = System.currentTimeMillis() - since >= 7 * 86_400_000L
    fun acknowledge() { if (file.delete()) retry.delete() }
    fun defer(reset: Boolean = false) {
        val now = System.currentTimeMillis()
        val next = now + (60_000L shl attempt.coerceIn(0, 8))
        val tmp = File("$retry.tmp")
        tmp.writeText(if (reset) "$now,0,0" else "$since,${attempt + 1},$next")
        check(tmp.renameTo(retry))
    }
}

/** Payload is the queue entry. Losing retry metadata never loses a note. */
internal class NotesOutbox(private val app: FolioApp, address: String) {
    val api = NotesApi(app, address)
    private val key = UUID.nameUUIDFromBytes(address.toByteArray())
    private val dir = File(app.noBackupFilesDir, "notes/$key")

    companion object {
        private val lock = Mutex()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val changes = MutableStateFlow(0)
        @Volatile private var recording: File? = null

        suspend fun flush(context: Context) = withContext(Dispatchers.IO) {
            val app = context.applicationContext as FolioApp
            val address = app.prefsStore.data.first().hubAddress
            if (address.isNotBlank()) NotesOutbox(app, address).drain()
        }
    }

    private fun newFile(ext: String): File {
        dir.mkdirs()
        return File(dir, "n_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}.$ext")
    }

    fun begin(): File {
        check(recording == null)
        return newFile("m4a").also { recording = it }
    }

    fun finish() {
        recording = null
        changed()
    }

    suspend fun write(text: String) = withContext(Dispatchers.IO) {
        runCatching {
            val target = newFile("txt")
            val temp = File("$target.tmp")
            temp.outputStream().use { it.write(text.toByteArray()); it.fd.sync() }
            check(temp.renameTo(target))
            changed()
        }.isSuccess
    }

    fun pending() = dir.listFiles().orEmpty().filter {
        it != recording && it.extension in setOf("txt", "m4a")
    }.map(::Pending).sortedByDescending { it.time }

    fun changed() {
        changes.update { it + 1 }
        scope.launch { drain() }
    }

    fun retry(item: Pending) {
        scope.launch {
            lock.withLock { runCatching { if (item.file.exists()) item.defer(reset = true) } }
            changed()
        }
    }

    private suspend fun drain() = lock.withLock {
        for (item in pending()) {
            currentCoroutineContext().ensureActive()
            if (item.failed || item.due > System.currentTimeMillis()) continue
            if (app.prefsStore.data.first().hubAddress != api.address) break
            if (runCatching { api.send(item.file, item.time) }.getOrDefault(false)) item.acknowledge()
            else runCatching { item.defer() }
            changes.update { it + 1 }
        }
    }
}
