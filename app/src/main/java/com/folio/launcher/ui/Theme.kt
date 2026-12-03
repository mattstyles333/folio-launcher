package com.folio.launcher.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

val PrintInk = Color(0xFFE8E0D4)
val PrintMute = Color(0xFF8A847C)
val VoidBlack = Color(0xFF050607)
val ChargeGreen = Color(0xFF6FBE6A)

/** The pass's one signal colour, and only one meaning: a session is asking you (brief sh-2a). */
val PassOrange = Color(0xFFFF8A3B)

/** A run that failed: the cross and the struck title, never orange. */
val PassFail = Color(0xFFE2564E)

/**
 * A run in progress, and only that (brief ind-2): a running row's line and its subagent dots, and
 * the rail's working capsules. Never a question, never a failure.
 */
val PassRun = Color(0xFF4FD1C5)

/**
 * PrintInk's hard drop, no blur: 1.2 dp down, like the playback glyphs'. A text shadow's offset is
 * drawn in pixels, so it is set from the density; a fixed 1.6 px was about half a dp on the S23.
 */
fun printShadow(density: Density): Shadow = Shadow(
    color = Color.Black.copy(alpha = 0.84f),
    offset = Offset(0f, with(density) { 1.2.dp.toPx() }),
    blurRadius = 0f,
)

/** [printShadow] at the screen's density. */
@Composable
@ReadOnlyComposable
fun printShadow(): Shadow = printShadow(LocalDensity.current)

private val FolioColors = darkColorScheme(
    primary = PrintInk,
    onPrimary = VoidBlack,
    background = VoidBlack,
    onBackground = PrintInk,
    surface = Color(0xFF101216),
    onSurface = PrintInk,
)

private val CrispText = PlatformTextStyle(includeFontPadding = false)

val ClockTimeStyle = TextStyle(
    fontFamily = FontFamily.Serif,
    fontWeight = FontWeight.Light,
    fontSize = 64.sp,
    letterSpacing = 0.5.sp,
    fontFeatureSettings = "tnum",
    platformStyle = CrispText,
)

val ClockAmPmStyle = TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontWeight = FontWeight.Light,
    fontSize = 13.sp,
    letterSpacing = 1.4.sp,
    platformStyle = CrispText,
)

val ClockDateStyle = TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontWeight = FontWeight.Normal,
    fontSize = 14.sp,
    letterSpacing = 1.4.sp,
    platformStyle = CrispText,
)

val QuoteStyle = TextStyle(
    fontFamily = FontFamily.Serif,
    fontWeight = FontWeight.Normal,
    fontSize = 16.sp,
    lineHeight = 22.sp,
    letterSpacing = 0.sp,
    platformStyle = CrispText,
    lineHeightStyle = LineHeightStyle(
        alignment = LineHeightStyle.Alignment.Center,
        trim = LineHeightStyle.Trim.Both,
    ),
)

val QuoteAuthorStyle = TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontWeight = FontWeight.Medium,
    fontSize = 12.sp,
    letterSpacing = 0.8.sp,
    platformStyle = CrispText,
)

/**
 * The pass's timers (brief sh-2a): Monospace, so a count's digits change width never and the row
 * around them never jumps while the seconds run.
 */
val PassTimerStyle = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontWeight = FontWeight.Medium,
    fontSize = 12.sp,
    letterSpacing = 0.2.sp,
    platformStyle = CrispText,
)

/** The counts line under the clock and the board's group labels: small caps, wide tracking. */
val PassCapsStyle = TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontWeight = FontWeight.Medium,
    fontSize = 10.sp,
    letterSpacing = 1.8.sp,
    platformStyle = CrispText,
)

/**
 * The counts line's digits (brief sh-2b): Monospace, so a flap keeps its cell and the counts after
 * it never jump while a digit turns over.
 */
val PassCountStyle = PassCapsStyle.copy(
    fontFamily = FontFamily.Monospace,
    fontWeight = FontWeight.Medium,
    letterSpacing = 0.6.sp,
)

/** A ticket's or a row's title: the one line that is a session's name. */
val PassTitleStyle = TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontWeight = FontWeight.Medium,
    fontSize = 14.sp,
    platformStyle = CrispText,
)

/** The quiet second line: a project label, what a ticket asks, a finished row's age. */
val PassAskStyle = TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontWeight = FontWeight.Normal,
    fontSize = 11.sp,
    platformStyle = CrispText,
)

/**
 * The docket's paper (brief pk-1): a step lighter than the home's own ground, so the sheet laid over
 * the pass reads as paper on it rather than a dialog box floating above it. It is in the VoidBlack
 * family, never a grey of its own.
 */
val DocketPaper = Color(0xFF15171B)

/**
 * A docket's words: the pass's own scale, never smaller than 12 sp, because the sheet is read at
 * arm's length with one thumb on it. Only the sizes change; the families and the ink stay the pass's.
 */

/** A session's name in a docket: serif, two lines at most. */
val DocketTitleStyle = TextStyle(
    fontFamily = FontFamily.Serif,
    fontWeight = FontWeight.Normal,
    fontSize = 20.sp,
    lineHeight = 26.sp,
    platformStyle = CrispText,
    lineHeightStyle = LineHeightStyle(
        alignment = LineHeightStyle.Alignment.Center,
        trim = LineHeightStyle.Trim.Both,
    ),
)

/** What a session last said: the reading size, with a little more room between the lines. */
val DocketReadStyle = TextStyle(
    fontFamily = FontFamily.Serif,
    fontWeight = FontWeight.Normal,
    fontSize = 16.sp,
    lineHeight = 24.sp,
    platformStyle = CrispText,
)

/** The docket's section labels (ASKS, LAST SAID) and its question marks: small caps, wide tracking. */
val DocketCapsStyle = TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontWeight = FontWeight.Medium,
    fontSize = 12.sp,
    letterSpacing = 1.8.sp,
    platformStyle = CrispText,
)

/** A docket's number and a question's "1 of 2 · ✓": the pass's Monospace, so a timer never jumps. */
val DocketMetaStyle = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontWeight = FontWeight.Medium,
    fontSize = 12.sp,
    letterSpacing = 0.2.sp,
    platformStyle = CrispText,
)

/** A question's header, and an ask's title: the sheet's own words for what it wants. */
val DocketLabelStyle = TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontWeight = FontWeight.Medium,
    fontSize = 15.sp,
    platformStyle = CrispText,
)

/** An ask's title: the same weight, a shade larger, so a form reads as a block of its own. */
val DocketAskTitleStyle = TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontWeight = FontWeight.Medium,
    fontSize = 16.sp,
    platformStyle = CrispText,
)

/** An option row's label, and the words in a typed answer's field. */
val DocketOptionStyle = TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontWeight = FontWeight.Normal,
    fontSize = 15.sp,
    lineHeight = 20.sp,
    platformStyle = CrispText,
)

/** The quiet lines: a description, a notice, "Couldn't read that session." */
val DocketSmallStyle = TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontWeight = FontWeight.Normal,
    fontSize = 13.sp,
    lineHeight = 18.sp,
    platformStyle = CrispText,
)

/** A permission's command or message: Monospace, wrapped, never ellipsised. */
val DocketMonoStyle = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontWeight = FontWeight.Normal,
    fontSize = 12.sp,
    lineHeight = 17.sp,
    platformStyle = CrispText,
)

/** The action bar's slabs: Send, Deny, Open in OpenCode, Hold to approve once. */
val DocketButtonStyle = TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontWeight = FontWeight.Medium,
    fontSize = 15.sp,
    lineHeight = 18.sp,
    letterSpacing = 0.3.sp,
    platformStyle = CrispText,
)

/**
 * The car board's one scale (brief cb-1): every size below is multiplied by it, so the board can be
 * tuned for a different car screen in one place. Nothing it draws is smaller than 18 sp.
 */
const val CarBoardScale = 1f

/** A page's title: two lines at most, and the largest words on the board. */
val CarPageTitleStyle = TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontWeight = FontWeight.Medium,
    fontSize = (30 * CarBoardScale).sp,
    lineHeight = (36 * CarBoardScale).sp,
    platformStyle = CrispText,
)

/** A queue row's title, and the heading of what a waiting session asks. */
val CarRowTitleStyle = TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontWeight = FontWeight.Medium,
    fontSize = (24 * CarBoardScale).sp,
    lineHeight = (30 * CarBoardScale).sp,
    platformStyle = CrispText,
)

/** What a session last said, and its numbered options. */
val CarBodyStyle = TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontWeight = FontWeight.Normal,
    fontSize = (24 * CarBoardScale).sp,
    lineHeight = (30 * CarBoardScale).sp,
    platformStyle = CrispText,
)

/** A page's meta line, a queue row's timer, the page number: monospace, so a timer never jumps. */
val CarMetaStyle = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontWeight = FontWeight.Medium,
    fontSize = (20 * CarBoardScale).sp,
    letterSpacing = 0.2.sp,
    platformStyle = CrispText,
)

/** The counts line and the ASKS / LAST SAID labels: small caps, wide tracking. */
val CarCapsStyle = TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontWeight = FontWeight.Medium,
    fontSize = (20 * CarBoardScale).sp,
    letterSpacing = 1.6.sp,
    platformStyle = CrispText,
)

/** The counts line's digits: monospace, so the line never shifts while a count changes. */
val CarCountStyle = CarCapsStyle.copy(
    fontFamily = FontFamily.Monospace,
    letterSpacing = 0.6.sp,
)

/** The empty board's clock: the largest thing on the car screen. */
val CarClockStyle = TextStyle(
    fontFamily = FontFamily.Serif,
    fontWeight = FontWeight.Light,
    fontSize = (96 * CarBoardScale).sp,
    letterSpacing = 0.5.sp,
    fontFeatureSettings = "tnum",
    platformStyle = CrispText,
)

@Composable
fun FolioTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = FolioColors,
        content = content,
    )
}
