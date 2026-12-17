package com.folio.launcher.home

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Idle print: swipe left for the AI app, swipe right for Google. Vertical is the sheet.
 * A direction whose callback is null belongs to a parent (the Sessions pager): the drag is left
 * unconsumed so the parent scrolls it.
 */
fun Modifier.detectPrintSwipe(
    enabled: Boolean,
    onSwipeLeft: (() -> Unit)?,
    onSwipeRight: (() -> Unit)?,
): Modifier = composed {
    val left = rememberUpdatedState(onSwipeLeft)
    val right = rememberUpdatedState(onSwipeRight)
    pointerInput(enabled, onSwipeLeft == null, onSwipeRight == null) {
        if (!enabled || (onSwipeLeft == null && onSwipeRight == null)) return@pointerInput
        val slop = viewConfiguration.touchSlop * 4f
        // A fling counts only when the finger also travelled its way: flicking back out of
        // a swipe right is not a swipe left.
        val flingTravel = 48.dp.toPx()
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val tracker = VelocityTracker()
            tracker.addPosition(down.uptimeMillis, down.position)
            var dragging = false
            var dx = 0f
            var dy = 0f
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Main)
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                val step = change.positionChange()
                dx += step.x
                dy += step.y
                tracker.addPosition(change.uptimeMillis, change.position)
                if (!dragging) {
                    if (hypot(dx, dy) < slop) {
                        if (!change.pressed) break
                        continue
                    }
                    if (abs(dx) > abs(dy)) {
                        val handler = if (dx > 0f) right.value else left.value
                        if (handler == null) break
                        dragging = true
                    } else {
                        break
                    }
                }
                change.consume()
                if (!change.pressed) {
                    val threshold = size.width * 0.18f
                    val vx = tracker.calculateVelocity().x
                    if (dx > threshold || (dx > flingTravel && vx > 900f)) right.value?.invoke()
                    else if (dx < -threshold || (dx < -flingTravel && vx < -900f)) left.value?.invoke()
                    break
                }
            }
        }
    }
}
