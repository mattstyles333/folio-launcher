package com.folio.launcher.home

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.folio.launcher.data.PeekAsk
import com.folio.launcher.data.PeekAskKind
import com.folio.launcher.data.PeekText
import com.folio.launcher.data.SessionPeek
import com.folio.launcher.data.SessionRules
import com.folio.launcher.data.SessionState
import com.folio.launcher.ui.PrintInk
import com.folio.launcher.ui.PrintMute
import com.folio.launcher.ui.QuoteStyle
import com.folio.launcher.ui.printShadow

/** How far a drag has to travel down, in px, before it counts as a dismiss (the Ask overlay's 80). */
private const val DismissAtPx = 80f

private val CardShape = RoundedCornerShape(16.dp)

/**
 * The peek card (brief folio-7): what one OpenCode session last said and what it is asking, in the
 * print's ink, serif and hard shadow over a dark scrim. It is read-only: answering and approving are
 * the next brief's, so the asks are drawn as text and the only action is "Open in OpenCode".
 *
 * A tap on the scrim, a drag down on it, Back (the caller's) or Home dismisses it. Presses on the
 * card itself are the card's: its tap detector consumes the down, so the scrim's tap and drag never
 * see a press that started on the card, and the card scrolls instead of dismissing. A full-size
 * overlay is a later sibling than the print and the rail, so their taps, swipes and holds never
 * hear a press from here either.
 */
@Composable
fun SessionPeekCard(
    peek: SessionPeek,
    readAtMs: Long,
    onDismiss: () -> Unit,
    onOpenApp: (String) -> Unit,
) {
    val shadow = printShadow()
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.90f))
            .pointerInput(Unit) {
                detectTapGestures(onTap = { onDismiss() })
            }
            .pointerInput(Unit) {
                var total = 0f
                detectVerticalDragGestures(
                    // Each drag on its own: small nudges must not add up to a dismiss.
                    onDragStart = { total = 0f },
                    onDragEnd = { if (total > DismissAtPx) onDismiss() },
                    onVerticalDrag = { _, dy -> total += dy },
                )
            }
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(horizontal = 18.dp, vertical = 16.dp),
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val cardMaxHeight = maxHeight * 0.82f
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .widthIn(max = 360.dp)
                    .heightIn(max = cardMaxHeight)
                    .clip(CardShape)
                    .background(Color.Black.copy(alpha = 0.62f))
                    .border(1.dp, PrintInk.copy(alpha = 0.14f), CardShape)
                    // The card's own press: consumed here, so the scrim's dismiss never fires on it.
                    .pointerInput(Unit) { detectTapGestures { } }
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 18.dp),
            ) {
                val ageMs = SessionRules.ageMs(readAtMs, peek.sinceMs)
                Text(
                    text = peek.title,
                    style = QuoteStyle.copy(shadow = shadow, fontSize = 19.sp, lineHeight = 25.sp),
                    color = PrintInk,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { heading() },
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = metaLine(peek, ageMs),
                    style = MetaStyle.copy(shadow = shadow),
                    color = PrintInk.copy(alpha = 0.62f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )

                // What it is asking: only while the row still needs you (the board is the truth).
                if (peek.state == SessionState.NeedsYou && peek.asks.isNotEmpty()) {
                    Spacer(Modifier.height(14.dp))
                    for (ask in peek.asks) {
                        AskBlock(ask, shadow)
                        Spacer(Modifier.height(10.dp))
                    }
                }

                Spacer(Modifier.height(12.dp))
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(PrintInk.copy(alpha = 0.14f)),
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    text = peek.said.ifEmpty { PeekText.NOTHING_SAID },
                    style = QuoteStyle.copy(shadow = shadow),
                    color = PrintInk,
                )

                if (peek.loading) {
                    Spacer(Modifier.height(10.dp))
                    Text("Reading…", style = NoteStyle, color = PrintMute)
                }
                if (peek.failed) {
                    Spacer(Modifier.height(10.dp))
                    Text("Couldn't read that session.", style = NoteStyle, color = PrintInk.copy(alpha = 0.72f))
                }

                if (peek.openInstalled) {
                    Spacer(Modifier.height(18.dp))
                    Row {
                        Text(
                            text = "Open in OpenCode",
                            style = ButtonStyle.copy(shadow = shadow),
                            color = PrintInk,
                            modifier = Modifier
                                .clip(RoundedCornerShape(20.dp))
                                .background(Color.White.copy(alpha = 0.10f))
                                .clickable(role = Role.Button) { onOpenApp(peek.openId) }
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                        )
                    }
                }
            }
        }
    }
}

/** "<project> · <state> · <age>", the project segment left out when the directory isn't known yet. */
private fun metaLine(peek: SessionPeek, ageMs: Long): String {
    val parts = ArrayList<String>(3)
    if (peek.project.isNotEmpty()) parts += peek.project
    parts += stateWord(peek.state)
    parts += ageLabel(ageMs)
    return parts.joinToString(" · ")
}

/** A question's title, fields and option labels; a permission's action, resources and message. */
@Composable
private fun AskBlock(ask: PeekAsk, shadow: Shadow) {
    Text(
        text = ask.title,
        style = QuoteStyle.copy(shadow = shadow, fontSize = 15.sp, lineHeight = 21.sp),
        color = PrintInk,
    )
    when (ask.kind) {
        PeekAskKind.Question -> {
            for (field in ask.fields) {
                Spacer(Modifier.height(8.dp))
                Text(field.title, style = FieldStyle.copy(shadow = shadow), color = PrintInk)
                if (field.description.isNotEmpty()) {
                    Spacer(Modifier.height(2.dp))
                    Text(field.description, style = BodyStyle, color = PrintInk.copy(alpha = 0.72f))
                }
                if (field.options.isNotEmpty()) {
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = field.options.joinToString("\n") { "· $it" },
                        style = BodyStyle,
                        color = PrintInk.copy(alpha = 0.86f),
                    )
                }
            }
        }
        PeekAskKind.Permission -> {
            // The command or path is shown whole: monospace, wrapped, never ellipsised.
            if (ask.resources.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = ask.resources.joinToString("\n"),
                    style = MonoStyle,
                    color = PrintInk.copy(alpha = 0.9f),
                )
            }
            if (ask.message.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text(ask.message, style = MonoStyle, color = PrintInk.copy(alpha = 0.82f))
            }
        }
    }
}

private val MetaStyle = TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontWeight = FontWeight.Normal,
    fontSize = 12.sp,
    letterSpacing = 0.8.sp,
)

private val FieldStyle = TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontWeight = FontWeight.Medium,
    fontSize = 13.sp,
)

private val BodyStyle = TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontWeight = FontWeight.Normal,
    fontSize = 13.sp,
    lineHeight = 18.sp,
)

private val MonoStyle = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontWeight = FontWeight.Normal,
    fontSize = 12.5.sp,
    lineHeight = 17.sp,
)

private val NoteStyle = TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontWeight = FontWeight.Normal,
    fontSize = 12.sp,
)

private val ButtonStyle = TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontWeight = FontWeight.Medium,
    fontSize = 14.sp,
    letterSpacing = 0.4.sp,
)
