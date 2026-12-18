package com.folio.launcher.home

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.folio.launcher.FolioApp
import com.folio.launcher.data.HomeLine
import com.folio.launcher.data.HomeLineKind
import com.folio.launcher.ui.DocketSmallStyle
import com.folio.launcher.ui.PassOrange
import com.folio.launcher.ui.PrintInk
import com.folio.launcher.ui.printShadow
import kotlinx.coroutines.withTimeoutOrNull

/** The three-row limit steps down with the font scale, as the rail's headline quote does. */
internal fun homeLineRowLimit(fontScale: Float): Int = when {
    fontScale <= 1.3f -> 3
    fontScale <= 2.0f -> 2
    else -> 1
}

/**
 * The agent-set lines under the clock, in order: a quiet secondary line each (the docket's own
 * quiet sans style, 13 sp), one line ellipsised, with a 6 dp mark in front — orange only for a
 * session that needs you. Rows sit in free space under the clock; hints and the caption win the
 * place above them. A tap is the row's own and so is a right-swipe; a mostly vertical drag is left
 * for the sheet pull the caller puts on [modifier].
 */
@Composable
fun HomeLinesStack(
    lines: List<HomeLine>,
    actionLabel: (HomeLine) -> String?,
    onTap: (HomeLine) -> Unit,
    onDismiss: (String) -> Unit,
    still: Boolean,
    modifier: Modifier = Modifier,
) {
    if (lines.isEmpty()) return
    val limit = homeLineRowLimit(LocalDensity.current.fontScale)
    val shadow = printShadow()
    // The hub hears which lines the home actually drew (the rows within this font scale's limit),
    // never lines that merely exist; lines outside the limit are reported when a row makes room.
    val hub = (LocalContext.current.applicationContext as? FolioApp)?.hubOrNull
    val drawnIds = remember(lines, limit) { lines.take(limit).map { it.id } }
    LaunchedEffect(drawnIds) {
        if (drawnIds.isNotEmpty()) hub?.onLinesDrawn(drawnIds)
    }
    DisposableEffect(Unit) {
        onDispose { hub?.onLinesHidden() }
    }
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        lines.take(limit).forEach { line ->
            // Keyed on the line's id so a removed row never lends its drag offset to the next.
            key(line.id) {
                HomeLineRow(
                    line = line,
                    actionLabel = actionLabel(line),
                    onTap = { onTap(line) },
                    onDismiss = { onDismiss(line.id) },
                    still = still,
                    shadow = shadow,
                )
            }
        }
    }
}

@Composable
private fun HomeLineRow(
    line: HomeLine,
    actionLabel: String?,
    onTap: () -> Unit,
    onDismiss: () -> Unit,
    still: Boolean,
    shadow: Shadow,
) {
    val tapNow = rememberUpdatedState(onTap)
    val dismissNow = rememberUpdatedState(onDismiss)
    Row(
        modifier = Modifier
            .widthIn(max = 340.dp)
            .heightIn(min = 48.dp)
            .swipeAwayToHide(key = line.id, still = still) { dismissNow.value() }
            // A tap is a tap only: a drag past touch slop (to the swipe or the sheet pull) or a
            // hold never counts as one, and a hold does nothing at all (no ringer). Assistive tech
            // gets the tap and Dismiss as actions.
            .pointerInput(line.id) {
                val slop = viewConfiguration.touchSlop
                val longPress = viewConfiguration.longPressTimeoutMillis
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    var moved = false
                    var up = false
                    var consumed = false
                    withTimeoutOrNull(longPress) {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Main)
                            val change = event.changes.firstOrNull { it.id == down.id }
                            if (change == null || change.isConsumed) {
                                consumed = true
                                break
                            }
                            if ((change.position - down.position).getDistance() > slop) {
                                moved = true
                                break
                            }
                            if (!change.pressed) {
                                up = true
                                break
                            }
                        }
                    }
                    if (!consumed && !moved && up) tapNow.value()
                }
            }
            .clearAndSetSemantics {
                contentDescription = if (line.detail.isNullOrBlank()) {
                    line.text
                } else {
                    "${line.text} · ${line.detail}"
                }
                role = Role.Button
                if (actionLabel != null) {
                    onClick(label = actionLabel) {
                        tapNow.value()
                        true
                    }
                }
                customActions = listOf(
                    CustomAccessibilityAction("Dismiss") {
                        dismissNow.value()
                        true
                    },
                )
            }
            .padding(horizontal = 28.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(6.dp)
                .background(
                    color = if (line.kind == HomeLineKind.Session) {
                        PassOrange
                    } else {
                        PrintInk.copy(alpha = 0.6f)
                    },
                    shape = CircleShape,
                ),
        )
        Spacer(Modifier.width(10.dp))
        Text(
            text = line.text,
            style = DocketSmallStyle.copy(shadow = shadow),
            color = PrintInk,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
    }
}
