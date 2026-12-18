package com.folio.launcher.home

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.folio.launcher.FolioApp
import com.folio.launcher.notebook.*
import com.folio.launcher.ui.*
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

private val stamp = DateTimeFormatter.ofPattern("d MMM · HH:mm").withZone(ZoneId.systemDefault())

@Composable
internal fun NotebookPage(visible: Boolean) {
    val app = LocalContext.current.applicationContext as FolioApp
    val queue by produceState<NotesOutbox?>(null, app) {
        val saved = app.hub.saved()
        if (saved.address.isNotEmpty()) value = NotesOutbox(app, saved.address)
    }
    queue?.let { Notebook(it, visible) }
}

@Composable
private fun Notebook(queue: NotesOutbox, visible: Boolean) {
    val scope = rememberCoroutineScope()
    val revision by NotesOutbox.changes.collectAsState()
    var search by remember { mutableStateOf("") }
    var draft by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var before by remember(search) { mutableStateOf<String?>(null) }
    var next by remember { mutableStateOf<String?>(null) }
    var notes by remember(search) { mutableStateOf(emptyList<Note>()) }
    var pending by remember { mutableStateOf(emptyList<Pending>()) }
    var selected by remember { mutableStateOf<Note?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var status by remember { mutableStateOf("Loading…") }
    LaunchedEffect(revision, visible, refresh) {
        pending = withContext(Dispatchers.IO) { queue.pending() }
        before = null
    }
    LaunchedEffect(search, before, revision, visible, refresh) {
        if (!visible) return@LaunchedEffect
        status = "Loading…"
        delay(300)
        val page = queue.api.list(search.trim(), before)
        if (page == null) {
            status = "Couldn’t load notes · Retry"
        } else {
            notes = ((if (before == null) emptyList() else notes) + page.items).distinctBy { it.id }
            next = page.before
            status = if (notes.isEmpty() && pending.isEmpty()) "No notes found" else ""
        }
    }
    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp), Arrangement.spacedBy(8.dp)) {
        Text("Notebook", style = QuoteStyle, color = PrintInk)
        TextField(search, { search = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Search notes") })
        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            items(pending) { item ->
                val kind = if (item.file.extension == "aac") "Voice note" else "Written note"
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("$kind · ${stamp.format(item.time)} · ${if (item.failed) "Failed" else "Pending"}",
                        Modifier.weight(1f).padding(vertical = 12.dp), style = DocketSmallStyle, color = PrintInk)
                    if (item.failed) TextButton({ queue.retry(item) }) { Text("Retry", color = PassOrange) }
                }
            }
            items(notes.filterNot { n -> pending.any { it.id == n.id } }, key = { it.id }) { note ->
                Column(Modifier.fillMaxWidth().clickable { selected = note }.padding(vertical = 12.dp)) {
                    Text(stamp.format(note.time), style = DocketSmallStyle, color = PrintInk)
                    Text(note.title, style = QuoteStyle, color = PrintInk, maxLines = 1)
                    Text(note.text.lineSequence().first(), style = DocketSmallStyle, color = PrintInk, maxLines = 1)
                }
            }
            item {
                if (status.isNotEmpty()) TextButton({ refresh++ }) { Text(status, color = PrintInk) }
                else if (next != null) TextButton({ before = next }) { Text("Older notes", color = PrintInk) }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextField(draft, { if (it.length <= 20_000) draft = it }, Modifier.weight(1f),
                enabled = !saving, maxLines = 4, label = { Text("Write") })
            TextButton({
                saving = true
                scope.launch {
                    if (queue.write(draft)) draft = "" else status = "Couldn’t save · Try Save again"
                    saving = false
                }
            }, enabled = !saving && draft.isNotBlank()) { Text("Save", color = if (draft.isBlank()) PrintMute else PrintInk) }
        }
        RecordSlab(queue, visible && selected == null)
    }
    selected?.let { note ->
        Reader(note, queue.api, { selected = null }) {
            selected = null
            notes = notes.filterNot { it.id == note.id }
            refresh++
        }
    }
}

@Composable
private fun Reader(note: Note, api: NotesApi, close: () -> Unit, deleted: () -> Unit) {
    var removing by remember { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(removing) {
        if (!removing) return@LaunchedEffect
        delay(3000)
        sending = true
        if (api.delete(note.id)) deleted() else {
            removing = false
            sending = false
            failed = true
        }
    }
    Dialog({ if (!sending) close() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(VoidBlack).safeDrawingPadding().padding(16.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(close, enabled = !sending) { Text("Back", color = PrintInk) }
                TextButton({ removing = !removing }, enabled = !sending) {
                    Text(if (sending) "Deleting…" else if (removing) "Undo" else "Delete", color = PassOrange)
                }
            }
            if (failed) Text("Couldn’t delete note", color = PrintInk)
            Text(stamp.format(note.time), style = DocketSmallStyle, color = PrintInk)
            Text(note.text, Modifier.verticalScroll(rememberScrollState()), style = DocketReadStyle, color = PrintInk)
        }
    }
}

@Composable
private fun RecordSlab(queue: NotesOutbox, visible: Boolean) {
    val context = LocalContext.current
    val mic = remember(queue) { NotesRecorder(context, queue) }
    val permission = Manifest.permission.RECORD_AUDIO
    val prefs = remember { context.getSharedPreferences("notebook", 0) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        prefs.edit { putBoolean("denied", !it) }
        mic.message = if (it) "Hold again to record" else "Allow microphone in App info to record"
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val enabled = visible && LocalWindowInfo.current.isWindowFocused &&
        lifecycle.currentStateAsState().value == Lifecycle.State.RESUMED
    DisposableEffect(mic, enabled) { onDispose { mic.stop() } }
    if (mic.message.isNotEmpty()) Text(mic.message, style = DocketSmallStyle, color = PrintInk)
    Box(Modifier.fillMaxWidth().height(80.dp).background(if (mic.active) PassOrange else PrintInk)
        .pointerInput(enabled, mic) {
            if (!enabled) return@pointerInput
            awaitEachGesture {
                val down = awaitFirstDown()
                val held = awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
                if (held.id != down.id || lifecycle.currentState != Lifecycle.State.RESUMED) return@awaitEachGesture
                if (context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                    if (!prefs.getBoolean("denied", false)) {
                        launcher.launch(permission)
                    } else mic.message = "Allow microphone in App info to record"
                    return@awaitEachGesture
                }
                try {
                    if (prefs.getBoolean("denied", false)) prefs.edit { remove("denied") }
                    mic.start()
                    while (mic.active) {
                        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed || change.isConsumed) break
                        change.consume()
                    }
                } finally { mic.stop() }
            }
        }, contentAlignment = Alignment.Center) {
        Text(if (mic.active) "Recording · Release to save" else "Hold to record", style = QuoteStyle, color = VoidBlack)
    }
}
