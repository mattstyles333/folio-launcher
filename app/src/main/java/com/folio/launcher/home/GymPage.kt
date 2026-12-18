package com.folio.launcher.home

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.folio.launcher.FolioApp
import com.folio.launcher.gym.*
import com.folio.launcher.health.rememberGymFinish
import com.folio.launcher.ui.*
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val title = QuoteStyle.copy(fontSize = 20.sp, fontFeatureSettings = "tnum")
private fun GymSet.label() = "${weight_kg.kg()} kg × $reps"
private fun date(raw: String) = LocalDate.parse(raw).format(DateTimeFormatter.ofPattern("d MMM", Locale.UK))

@Composable
internal fun GymPage(visible: Boolean) {
    val store = (LocalContext.current.applicationContext as FolioApp).gym
    val state by store.state.collectAsState()
    val waiting by store.waiting.collectAsState()
    val failed by store.failed.collectAsState()
    val finish = rememberGymFinish()
    val active = visible && LocalWindowInfo.current.isWindowFocused
    val view = LocalView.current
    if (active && state?.open_workout != null) LifecycleResumeEffect(view) {
        val previous = view.keepScreenOn
        view.keepScreenOn = true
        onPauseOrDispose { view.keepScreenOn = previous }
    }
    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp), Arrangement.spacedBy(8.dp)) {
        val block = state
        if (block == null) Text("Workouts come from your hub. Syncing…", style = gymMeta, color = PrintInk)
        else key(block.open_workout?.id) {
            val open = block.open_workout
            val plan = block.next
            var confirm by remember { mutableStateOf(false) }
            var minutes by remember { mutableLongStateOf(0) }
            LaunchedEffect(active, open?.started_at) {
                if (open != null && active) while (true) {
                    val elapsed = Duration.between(Instant.parse(open.started_at), Instant.now()).toMillis().coerceAtLeast(0)
                    minutes = elapsed / 60000
                    delay(60000 - elapsed % 60000)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Name(plan.name, Modifier.weight(1f))
                Meta(if (open == null) "Not started" else "$minutes min")
                if (open != null) TextButton({ confirm = true }, Modifier.heightIn(min = 56.dp)) { Meta("Finish") }
            }
            if (failed) Meta("Not saved · check storage or sync your hub, then try again")
            else if (waiting) Meta("Saved on the phone · sends when there’s signal")
            if (open == null) {
                val last = plan.exercises.mapNotNull { it.last?.date }.maxOrNull()
                Meta(if (last == null) "First ${plan.name}" else "Next up: ${plan.name} · last ${plan.name.lowercase()} ${date(last)}")
                GymAction("Start workout", store::start)
                LazyColumn { items(plan.exercises) { Preview(it, false, null) } }
            } else {
                Session(store, block, open, active)
                if (confirm) AlertDialog(
                    onDismissRequest = { confirm = false },
                    title = { Name("Finish ${plan.name}?") },
                    text = { Meta("${open.sets.size} sets · $minutes min") },
                    confirmButton = { GymAction("Finish") { confirm = false; store.change(open) { finish(open) } } },
                    dismissButton = { TextButton({ confirm = false }, Modifier.heightIn(min = 56.dp)) { Meta("Keep going") } },
                )
            }
        }
    }
}

@Composable
private fun ColumnScope.Session(store: GymStore, block: GymBlock, open: Workout, active: Boolean) {
    val planned = block.next.exercises
    var added by rememberSaveable { mutableStateOf(emptyList<String>()) }
    val lifts = (planned + (added + open.sets.map { it.exercise_id }).distinct().map { id ->
        block.exercises.find { it.id == id }?.lift() ?: Lift(id, id)
    }).distinctBy { it.exercise_id }
    var selected by rememberSaveable { mutableStateOf(lifts.first().exercise_id) }
    val lift = lifts.find { it.exercise_id == selected } ?: lifts.first()
    val sets = open.sets.filter { it.exercise_id == lift.exercise_id }.sortedBy { it.set_index }
    var editIndex by rememberSaveable { mutableIntStateOf(0) }
    val edit = sets.find { it.set_index == editIndex }
    var until by rememberSaveable { mutableLongStateOf(0) }
    var seconds by rememberSaveable { mutableIntStateOf(0) }
    val undo = remember { mutableStateListOf<Pair<Long, GymSet>>() }
    var picker by remember { mutableStateOf(false) }
    val scroll = rememberScrollState()
    LaunchedEffect(selected, editIndex) { scroll.scrollTo(0) }
    fun select(id: String) { selected = id; editIndex = 0; picker = false }
    Column(Modifier.weight(1f).verticalScroll(scroll), Arrangement.spacedBy(8.dp)) {
        Name(lift.name)
        val number = edit?.set_index ?: GymLog.nextIndex(sets)
        Meta("Set $number" + if (lift.sets > 0) " of ${lift.sets}" else "")
        val target = lift.target
        Text(target?.label() ?: "Pick a weight you can lift 10 times", Modifier.fillMaxWidth(),
            style = if (target == null) title else ClockTimeStyle.copy(fontSize = 56.sp),
            color = PrintInk, textAlign = TextAlign.Center)
        lift.last?.let { history ->
            var previous: Double? = null
            val line = history.sets.joinToString { set ->
                val prefix = if (previous == set.weight_kg) "" else "${set.weight_kg.kg()} × "
                previous = set.weight_kg
                prefix + set.reps
            }
            Meta("Last: $line · ${date(history.date)}")
        }
        key(lift.exercise_id, edit?.set_index, number) {
            GymControls(lift, block.exercises.find { it.id == lift.exercise_id }?.kind, sets, edit, active,
                until, seconds, { until = 0 }) { set ->
                store.change(open, set) {
                    editIndex = 0
                    if (edit == null && lift.rest_s > 0) {
                        seconds = lift.rest_s
                        until = System.currentTimeMillis() + seconds * 1000L
                    }
                }
            }
        }
        sets.forEach { set ->
            key(set.exercise_id, set.set_index) {
                SetRow(set, { editIndex = set.set_index; until = 0 }) {
                    store.change(open, set, delete = true) {
                        editIndex = 0
                        undo.add(System.nanoTime() to set)
                    }
                }
            }
        }
        lifts.filter { it != lift }.forEach { other ->
            Preview(other, other.sets > 0 && open.sets.count { it.exercise_id == other.exercise_id } >= other.sets) {
                select(other.exercise_id)
            }
        }
        TextButton({ picker = true }, Modifier.fillMaxWidth().heightIn(min = 56.dp)) { Meta("Add exercise") }
    }
    undo.forEach { entry ->
        key(entry.first) {
            val deleted = entry.second
            LaunchedEffect(entry) { delay(3000); undo.remove(entry) }
            TextButton({
                val existing = open.sets.filter { it.exercise_id == deleted.exercise_id }
                val restore = if (existing.none { it.set_index == deleted.set_index }) deleted
                    else deleted.copy(set_index = GymLog.nextIndex(existing))
                store.change(open, restore) { undo.remove(entry) }
            }, Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
                Meta("Set ${deleted.set_index} deleted · Undo")
            }
        }
    }
    if (picker) AlertDialog(onDismissRequest = { picker = false }, title = { Name("Add exercise") },
        confirmButton = { TextButton({ picker = false }, Modifier.heightIn(min = 56.dp)) { Meta("Cancel") } },
        text = {
            LazyColumn {
                items(block.exercises) { entry ->
                    Preview(entry.lift(), false) { added = (added + entry.id).distinct(); select(entry.id) }
                }
            }
        })
}

@Composable
private fun SetRow(set: GymSet, edit: () -> Unit, delete: () -> Unit) {
    val state = rememberSwipeToDismissBoxState()
    val scope = rememberCoroutineScope()
    SwipeToDismissBox(state, backgroundContent = { Meta("Delete") }, enableDismissFromStartToEnd = false,
        onDismiss = { delete(); scope.launch { state.reset() } }) {
        Box(Modifier.fillMaxWidth().background(DocketPaper).heightIn(min = 56.dp).clickable(onClick = edit)
            .semantics { customActions = listOf(CustomAccessibilityAction("Delete set") { delete(); true }) },
            contentAlignment = Alignment.CenterStart) { Meta("${set.set_index}     ${set.label()}") }
    }
}

@Composable
private fun Preview(lift: Lift, done: Boolean, click: (() -> Unit)?) {
    Row(Modifier.fillMaxWidth().then(if (click == null) Modifier else Modifier.clickable(onClick = click))
        .heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        Name(lift.name, Modifier.weight(1f))
        Meta((lift.target?.label() ?: lift.rep_range.takeIf { it.isNotEmpty() }?.let {
            "${lift.sets} × ${it.joinToString("–")}"
        }.orEmpty()) + if (done) "  ✓" else "")
    }
}

@Composable
private fun Meta(text: String) = Text(text, style = gymMeta, color = PrintInk.copy(alpha = .8f))

@Composable
private fun Name(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier, style = title, color = PrintInk, maxLines = 1, overflow = TextOverflow.Ellipsis)
