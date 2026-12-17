package com.folio.launcher.home

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.folio.launcher.data.BoardSession
import com.folio.launcher.data.SessionGroups
import com.folio.launcher.ui.FrostScrim
import com.folio.launcher.ui.FrostedGround
import com.folio.launcher.ui.PassCapsStyle
import com.folio.launcher.ui.PrintMute

/**
 * The full board behind a "+N more" (brief sh-2a): every waiting ticket, every running row and
 * every finished row, in the same shapes as the pass, scrollable where the pass never is. It is an
 * overlay of its own: Back, its Close line or Home close it; while it is open the home's own
 * gestures are off. A row here closes the board and opens that session's peek card, exactly as the
 * row on the pass would; a hold closes it and opens the session in the OpenCode app.
 */
@Composable
fun SessionsBoard(
    groups: SessionGroups,
    readAtMs: Long,
    clock: State<Long>,
    onOpen: (BoardSession) -> Unit,
    onClose: () -> Unit,
    /** The link is down (brief folio-off-3): the held rows keep the timers they were read with. */
    stale: Boolean = false,
    /** An old board before this start's first read (brief fl-1b): the same still rows, undimmed. */
    preRead: Boolean = false,
    /** The pass's frosted print and the ringer's grade (brief fp-1): the board's ground, as the pass's. */
    frost: ImageBitmap? = null,
    saturation: Float = 1f,
    /** A hold on a row: that session straight in the OpenCode app, as on the pass. */
    onHold: ((BoardSession) -> Unit)? = null,
) {
    val rowClock: State<Long> =
        if ((stale || preRead) && readAtMs > 0L) remember(readAtMs) { mutableLongStateOf(readAtMs) } else clock
    Box(Modifier.fillMaxSize()) {
    // The board is read row after row without plates, so its scrim is the darker page one.
    FrostedGround(frost = frost, saturation = saturation, scrim = FrostScrim.Page)
    Column(
        Modifier
            .fillMaxSize()
            .windowInsetsPadding(
                WindowInsets.safeDrawing.only(
                    WindowInsetsSides.Top + WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom,
                ),
            )
            .semantics { paneTitle = "The pass" },
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 20.dp, top = 16.dp, end = 20.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("THE PASS", style = PassCapsStyle, color = PrintMute)
            Spacer(Modifier.weight(1f))
            Text(
                text = "Close",
                style = PassCapsStyle,
                color = PrintMute,
                modifier = Modifier
                    .clickable(onClick = onClose)
                    .semantics {
                        role = Role.Button
                        contentDescription = "Close the pass"
                    },
            )
        }
        LazyColumn(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                // Brief folio-off-3: the held rows dim exactly as the pass's do while the link is down.
                .alpha(if (stale) 0.6f else 1f),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            if (groups.waiting.isNotEmpty()) {
                item { BoardLabel("WAITING", groups.waiting.size) }
                items(groups.waiting, key = { "w-${it.openId}" }) { session ->
                    WaitingTicket(session, readAtMs, rowClock, lines = 2, onOpen = onOpen, onHold = onHold)
                }
            }
            if (groups.running.isNotEmpty()) {
                item { BoardLabel("RUNNING", groups.running.size) }
                items(groups.running, key = { "r-${it.openId}" }) { session ->
                    RunningRow(session, readAtMs, rowClock, onOpen, onHold = onHold)
                }
            }
            if (groups.finished.isNotEmpty()) {
                item { BoardLabel("DONE", groups.finished.size) }
                items(groups.finished, key = { "f-${it.openId}" }) { session ->
                    FinishedRow(session, readAtMs, rowClock, onOpen, onHold = onHold, quoted = true)
                }
            }
        }
    }
    }
}

/** One group's small-caps label on the board, with its count. */
@Composable
private fun BoardLabel(label: String, count: Int) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(top = 16.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = PassCapsStyle, color = PrintMute)
        Spacer(Modifier.width(8.dp))
        Text("$count", style = PassCapsStyle, color = PrintMute)
    }
}
