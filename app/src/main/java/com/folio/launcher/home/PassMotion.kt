package com.folio.launcher.home

import android.animation.ValueAnimator
import android.content.Context
import android.os.PowerManager
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.folio.launcher.data.BoardSession
import com.folio.launcher.ui.PassCountStyle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The pass's motion (brief sh-2b): one shared transition for the whole pass, the ticket one-shots
 * that must not run when nothing is live, and the header's split-flap digits. Durations are the
 * brief's targets, and every value is read in layout or draw, never in composition.
 */

/** A running row's band, one 2.6 s lap left to right. */
private const val BAND_MS = 2_600

/** The orange edge's breath, 1.5 s each way. */
private const val BREATHE_MS = 1_500

/** One header digit's fold: the top half falls, the new digit behind it. */
private const val FLIP_MS = 220

/** A new ticket's 12 dp drop, with a small overshoot before it settles. */
private const val STAMP_MS = 160

/** A ticket tearing off: right and out. */
private const val TEAR_MS = 220

/** How long a departing ticket is kept at most, so its departure can always finish. */
private const val TEAR_HOLD_MS = 400L

/** Each row starts its band a little behind the one above it, so no two tracks run in step. */
private const val BAND_STAGGER = 0.19f

/** The stamp's drop and the tear-off's slide, in dp. */
internal const val STAMP_DROP_DP = 12f
internal const val TEAR_SLIDE_DP = 40f

/** A ticket's edge at rest is this faint, so the breath has somewhere to go. */
internal const val BREATHE_MIN = 0.55f

/** The band's length as a share of the track it runs along. */
internal const val BAND_SHARE = 0.28f

/** A ticket coming in: gravity takes it, it lands just past, and settles back. */
internal val stampSpec = keyframes<Float> {
    durationMillis = STAMP_MS
    0f at 0
    0.10f at 40
    0.55f at 90
    1.06f at 130
    1f at STAMP_MS
}

/** The tear-off's curve: it leaves, gathering speed. */
private val tearSpec = tween<Float>(durationMillis = TEAR_MS, easing = CubicBezierEasing(0.3f, 0f, 0.7f, 1f))

/** The pass's one transition: the running band's lap and the waiting edge's breath. */
@Stable
internal class PassMotion(
    /** 0..1 once per [BAND_MS]: where the bright band is on every running row's track. */
    val band: State<Float>,
    /** 0..1 and back every [BREATHE_MS]: the orange edge's breath. */
    val breathe: State<Float>,
)

/**
 * One `rememberInfiniteTransition` for the whole pass, and none at all when nothing on it is live
 * (brief sh-2b item 6): while no running row or waiting ticket is drawn, while the read is stale,
 * while the sheet is open or an overlay covers the home, and while the system says no motion.
 */
@Composable
internal fun rememberPassMotion(live: Boolean): PassMotion? {
    if (!live) return null
    val transition = rememberInfiniteTransition(label = "the-pass")
    val band = transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = BAND_MS, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "pass-band",
    )
    val breathe = transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = BREATHE_MS, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "pass-breathe",
    )
    return remember(band, breathe) { PassMotion(band, breathe) }
}

/** [index]'s place in the band's lap, a beat behind the row above it. Read in draw only. */
internal fun bandPhase(progress: Float, index: Int): Float =
    ((progress - index * BAND_STAGGER) % 1f + 1f) % 1f

/** The orange edge's alpha for the shared [PassMotion.breathe] value. Read in draw only. */
internal fun breatheAlpha(progress: Float): Float = BREATHE_MIN + (1f - BREATHE_MIN) * progress

/**
 * What the system allows (brief sh-2b item 6), detected as `home/Parallax.kt` does it and asked
 * again on every resume: "Remove animations" off means no infinite transition and no one-shot;
 * power saving stills the infinite transition too.
 */
@Stable
internal class PassMotionAllowed(
    /** `ValueAnimator.areAnimatorsEnabled()`: the system's "Remove animations" is off. */
    val animatorsOn: Boolean,
    /** `PowerManager.isPowerSaveMode`: the phone is saving power. */
    val powerSaving: Boolean,
) {
    /** No infinite transition: nothing moves at all. */
    val still: Boolean get() = !animatorsOn || powerSaving

    /** The one-shots (flip, stamp, tear-off) are dropped only with "Remove animations". */
    val oneShots: Boolean get() = animatorsOn
}

@Composable
internal fun rememberPassMotionAllowed(): PassMotionAllowed {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var allowed by remember { mutableStateOf(readPassMotionAllowed(context)) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) allowed = readPassMotionAllowed(context)
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    return allowed
}

private fun readPassMotionAllowed(context: Context): PassMotionAllowed =
    PassMotionAllowed(
        animatorsOn = ValueAnimator.areAnimatorsEnabled(),
        powerSaving = context.getSystemService(PowerManager::class.java).isPowerSaveMode,
    )

/** A waiting ticket that has left the list and is still sliding off the pass (brief sh-2b item 5). */
internal class PassDeparture(
    val session: BoardSession,
    /** The waiting index it left from: where the ghost stays while the pass closes up. */
    val index: Int,
    val lines: Int,
) {
    /** 0..1 over [TEAR_MS]; read in draw only. */
    val tear = Animatable(0f)
}

/**
 * The pass's ticket one-shots (brief sh-2b items 4 and 5): which waiting rootIds are new on this
 * read, so each stamps in once, and which have left and are tearing off for at most
 * [TEAR_HOLD_MS]. It only moves when [onRead] is handed a read it has not seen; when the read goes
 * stale (or the pass is covered) the ghosts go at once and the next read is a baseline: nothing
 * stamps on the way back from stale, and no ghost outlives it.
 */
@Stable
internal class PassTicketMotion {
    /** The last read seen and the waiting rows it showed; null means "first composition". */
    private var readAt = 0L
    private var previous: List<BoardSession>? = null

    /** RootIds new on the current read, and that read's clock, so a row can key its one-shot. */
    var stamps: Set<String> by mutableStateOf(emptySet())
        private set
    var stampAt: Long by mutableLongStateOf(0L)
        private set

    /** The tickets still sliding off; empty again [TEAR_HOLD_MS] after they left. */
    val departing = mutableStateListOf<PassDeparture>()

    fun onRead(
        waiting: List<BoardSession>,
        readAtMs: Long,
        lines: Int,
        stale: Boolean,
        enabled: Boolean,
        scope: CoroutineScope,
    ) {
        // A stale read is not a read: no ghost is kept and nothing stamps on the way back.
        if (stale) {
            departing.clear()
            previous = null
            return
        }
        if (readAtMs == readAt) return
        val before = previous
        // A gap this long is stale even when the poll never said so: treat it as a fresh baseline.
        val resumed = readAt > 0L && readAtMs - readAt >= PASS_STALE_MS
        val ids = waiting.map { it.rootId }.toSet()
        readAt = readAtMs
        previous = waiting

        // A ticket that came back within the hold cancels its departure.
        departing.removeAll { it.session.rootId in ids }

        stamps = when {
            before == null || resumed || !enabled -> emptySet()
            else -> ids - before.map { it.rootId }.toSet()
        }
        stampAt = readAtMs
        if (before == null || resumed || !enabled) return

        // Item 5: a waiting ticket that has left slides right and fades, then its space is gone.
        before.forEachIndexed { index, session ->
            if (session.rootId in ids) return@forEachIndexed
            if (departing.any { it.session.rootId == session.rootId }) return@forEachIndexed
            val ghost = PassDeparture(session, index, lines)
            departing += ghost
            scope.launch {
                ghost.tear.animateTo(1f, tearSpec)
                delay(TEAR_HOLD_MS - TEAR_MS)
                departing.remove(ghost)
            }
        }
    }
}

/**
 * The pass's ticket bookkeeping for the read it was handed. [enabled] is the system's "Remove
 * animations" and the pass's own stillness: with either, no one-shot runs, though the read is still
 * tracked so the shown list is always the data's.
 */
@Composable
internal fun rememberPassTickets(
    waiting: List<BoardSession>,
    readAtMs: Long,
    lines: Int,
    stale: Boolean,
    enabled: Boolean,
): PassTicketMotion {
    val scope = rememberCoroutineScope()
    val motion = remember { PassTicketMotion() }
    LaunchedEffect(waiting, readAtMs, lines, stale, enabled) {
        motion.onRead(waiting, readAtMs, lines, stale, enabled, scope)
    }
    return motion
}

/**
 * A header count's digits (brief sh-2b item 3): each digit that changes folds its top half down
 * over the new one, like a split-flap board. [flip] is false under "Remove animations", and no
 * digit flips on first composition.
 */
@Composable
internal fun FlipCount(count: Int, colour: Color, flip: Boolean) {
    val digits = count.toString()
    Row {
        digits.forEachIndexed { index, digit ->
            key(index) { FlipDigit(digit, colour, flip) }
        }
    }
}

/**
 * One digit, in its monospace cell: the new digit behind, and the old one's top half hinged at the
 * split line, folding down for [FLIP_MS]. Both are read in draw; nothing recomposes per frame.
 */
@Composable
private fun FlipDigit(digit: Char, colour: Color, flip: Boolean) {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val laid = remember(digit) { measurer.measure(digit.toString(), PassCountStyle, maxLines = 1) }
    val cellWidth = with(density) { laid.size.width.toDp() }
    val cellHeight = with(density) { laid.size.height.toDp() }

    var shown by remember { mutableStateOf(digit) }
    val fold = remember { Animatable(1f) }
    LaunchedEffect(digit) {
        if (shown == digit) return@LaunchedEffect
        if (!flip) {
            shown = digit
            return@LaunchedEffect
        }
        fold.snapTo(0f)
        fold.animateTo(1f, tween(durationMillis = FLIP_MS, easing = FastOutSlowInEasing))
        shown = digit
        fold.snapTo(1f)
    }

    Box(Modifier.size(cellWidth, cellHeight)) {
        Text(text = digit.toString(), style = PassCountStyle, color = colour, maxLines = 1)
        if (shown != digit) {
            // The old digit's top half only, clipped at the split and hinged there, falling away.
            Box(
                Modifier
                    .align(Alignment.TopStart)
                    .size(cellWidth, cellHeight / 2)
                    .clipToBounds()
                    .graphicsLayer {
                        rotationX = -90f * fold.value
                        transformOrigin = TransformOrigin(0.5f, 1f)
                    },
            ) {
                Text(text = shown.toString(), style = PassCountStyle, color = colour, maxLines = 1)
            }
        }
    }
}
