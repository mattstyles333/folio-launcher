# Opagent — home

The print and the Sessions home: the panel it is laid out on, what is on screen, what a gesture does,
and what is drawn where.

## Layout target

Primary device is a **Galaxy S23** on Android 14+ (One UI): 6.1" 1080×2340 (19.5:9), ~425 ppi,
centre punch-hole, 120 Hz AMOLED, gesture nav, rounded corners.

- Use `WindowInsets.safeDrawing` (cutout + bars), not raw percentages of another panel.

- Clock sits just under the status/cutout band. Idle has no ringer chrome — long-press the print.

- Bing fetch uses the real `DisplayMetrics` size plus the parallax bleed (the print: 1166×2527 on
  the S23's 1080×2340), never a hardcoded size. Ask Bing for its portrait crop of the UHD master at
  the print's size first (`_UHD.jpg&w=W&h=H&rs=1&c=4&qlt=90`, about 0.6–0.8 MB instead of the
  original's 3.6 MB), and keep it only when its header reads exactly W×H (`BingImage.isPrintCrop`).
  Otherwise the UHD original is next: crop a portrait window and shrink it to the print only when
  it's larger. A smaller window (Bing's 997×2160 UHD strip on the S23) stays as decoded, and the
  GPU's crop stretches it once (`CoverCrop.shrinks`). Do not prefer Bing's 1080×1920 file.

- Portrait only. Prefer 120 Hz when the panel offers it.

- Parallax is a few millimetres and must unregister on pause. It holds still (centred) under Remove
  animations or Power saving (checked on resume), and holds its offset while a develop or overlay
  has it off.

## Architecture

| Area | Where |
|---|---|
| Home composition | `home/HomeScreen.kt` |
| Print + ringer grades | `home/WallpaperLayer.kt` (full colour / 50% sat / grey) |
| Rail + pull-up sheet | `home/Rail.kt`, `home/Sheet.kt`, `recents/ExpandingDock.kt` — the four-icon rail, finger-tracked sheet, LazyGrid of every app |
| App shortcuts | `data/AppShortcuts.kt` (`AppShortcut`; `AppShortcuts.pick`: enabled only, manifest first, then dynamic, each by the app's rank, four at most). `AppRepository.shortcuts` / `startShortcut`: `LauncherApps.getShortcuts` (MATCH_MANIFEST \| MATCH_DYNAMIC, the held icon's own activity) only while `hasShortcutHostPermission()` (Opagent is Home); every call in `runCatching`, because a role lost mid-call or a locked user throws. Read off the main thread on each long-press (`HomeViewModel.shortcuts`), no cache. Menu UI: `home/AppMenu.kt` (`AppMenuOverlay`, hosted by `HomeScreen` above search; anchored to the held icon through `MenuAnchor`; VoidBlack card; icons at 24 dp in the ringer's grade). |
| Ringer develop | Long-press print — `GradeReveal` circular clip in `home/WallpaperLayer.kt`; on the pass its wash is drawn over the ground in `home/HomeScreen.kt` |
| Onboarding | Role → Bing auto-fetch → one Allow walk (DND, usage, then notification access for Spotify). All skippable. The walk is `onboarding/AccessWalk.kt`, driven by `data/RingerAccessCoordinator.kt` (survives process death); the activity only opens the Settings screen it's asked for. Set as Home (onboarding or Settings) opens the system's Home app settings when the role request comes back refused within 500 ms, i.e. without its dialog ("Don't ask again"). |
| Pages registry | `home/Pages.kt` — `HomePage` (wire names `notebook`, `home`, `sessions`, `day`, `gym`), `PageLayout(pages, homeIndex)` and pure `PageOrder.resolve(order, available, firstRight)`: unknown or unavailable pages dropped, each once, home always exactly once even if the order omits it, and `firstRight` placed directly right of home when available. Default order is the hub contract's `pages.order` (`notebook, home, sessions, day, gym`). `HomeViewModel` computes today's layout: Home always, plus Sessions only in Sessions style with OpenCode set, so today's phone is `[Home, Sessions]` or Home alone with no pager. Hub config and place profiles feed it later. |
| Bing prints | `data/BingClient.kt` (archive, parallel, cached on disk per day; Bing's print-size crop first), `data/PrintController.kt` (first / daily / next / previous / local photo / Your photos), `data/WallpaperRepository.kt` (region-decodes only the portrait crop; a picked photo is stored as its cover window at print size, `CoverCrop.coverSize`; Your photos live in `files/roll/`). Prefs store the Bing identity (`bingId`; the last ten in `recentBingIds`), never a list position. The roll is stored as file names and positions (`rollFiles`; `rollAt` / `rollPrevAt`, swapped by Previous print as `bingId` / `bingPrevId` are; `rollDay`), never a picker URI. |
| Quotes | `assets/quotes.json` + `data/QuoteBank.kt` — one line per day, salt++ on Bing. With a key, `data/QuoteFit.kt`: Jev picks from a 60-quote shortlist (headed by the plain daily pick) the one that suits the new Bing print's title + credit line; the bank index is stored as `quoteFit` in the same prefs write as `bingId` (and swapped with `quotePrevFit` on Previous print), so print and quote change together. Local photos and Your photos keep the plain daily pick (no Jev fit, no salt++). |
| Now playing / charge | `data/DeviceSignals.kt`, `home/PlaybackStrip.kt`. Charge hairline is a full oval around the clock. |

### Home styles

- `Sessions` or `Print`, one switch, stored in Prefs and chosen in Settings › Home (brief sh-3): the
  stored choice while OpenCode is configured, else Sessions once it is, and always Print while it
  isn't (`Prefs.resolvedHomeStyle`, `data/PrefsStore.kt`). While OpenCode isn't configured the row
  says "Print · connect OpenCode for Sessions" and a tap stores nothing.
- Print is the photograph, one page, with no pager.
- Sessions is two sideways pages today (brief b5): page 0 is the photograph home, drawn exactly as
  Print style draws it (quote or Pulse Rail, clock, home lines, hints), and page 1 is the pass.
  Swipe left on the photograph to reach the pass; swipe right on page 1, Back, or Home returns to
  the photograph (swipe right on page 0 is Google Search, as in Print style). The photograph is
  home on every start, unlock, Home-button press and after an update: the pass never takes over by
  itself, and the old 30 s linger and live-board swap are gone. The one exception is a refused
  password: in that state the home starts on the pass (or moves there when the refusal is learned)
  so its "refused the password" line shows. Paging between the pages is the one sideways movement;
  vertical "home never scrolls" still holds.
- The pager is Compose `HorizontalPager`, fed by the `PageLayout` in `HomeUiState` (`home/Pages.kt`,
  resolved in `HomeViewModel`): N pages in the configured order. Home draws the photograph,
  Sessions the pass in Sessions style with OpenCode set. Notebook and Gym require a configured hub.
  The start page is Home (or Sessions when
  `startOnPass`). The wallpaper ground is one full-screen layer under the pages and does not slide;
  the frosted print and pass scrim fade in with the pager's offset relative to the Sessions page,
  read in draw only. Each page draws its own `ClockCluster` (the photograph's quote/Pulse Rail sits
  above the clock and the pass's rows below it, as today); the bottom box (playback strip, dock,
  Search) is shared and does not slide. Paging is enabled only while the app sheet is at rest closed
  and no overlay is open (search, Ask, docket, the "+N more" board, app menu, pin picker,
  onboarding). A vertical drag still goes to the sheet or shade on every page; a horizontal drag
  pages, and the sheet pull breaks on a mostly horizontal drag. A finger swipe follows the finger;
  programmatic moves (Home button, Back, start, a home line's `open_page:`) use `scrollToPage`
  (instant) under Remove animations or power saving and `animateScrollToPage` otherwise. Nothing
  moves on first load: the pager starts settled on its start page with no slide, and the screen
  resets to the photograph while stopped so the first frame back after unlock is the photograph.
  6 dp page dots — one per page — sit centred between the dock and the playback strip, shown only
  when there is a pager; the settled dot is full `PrintInk` and the others reduced, with the print's
  hard shadow, and the Sessions dot is `PassOrange` while a session is waiting. No animation beyond
  the dots' alpha following the page offset in draw.
- The board is the one this process last read, or the one `data/BoardStore.kt` kept on disk from the
  last good read, and the pass page draws it at once when swiped to (brief fl-1): the photograph is
  first on every ordinary start and this start's read updates the rows in place — no flash of the
  pass. Its rows are judged at the moment it was read until a read answers (windows never age out
  during an outage), and every look keeps it — the pass, the photograph's rail, Print style's rail —
  until a read answers, a 401, or a new server or password, which deletes the file. An old board
  (more than two minutes, this start's first read not landed) stands still — timers at that read, no
  motion — without dimming or a cue; the 0.6 dim and the "Offline · last seen" line stay the link's
  own for Offline and NotAnswering. `data/PassPresence.kt` is the rule, pure and taking values;
  `HomeViewModel.buildState` steps it once per rebuild and `HomeUiState.startOnPass` is the one
  start flag home reads (true only for a refused password in Sessions style). The pass's ticker and
  motion run only while page 1 is the settled page (and pause while covered, as today); the
  off-screen page does no live work.
- Settings › Motion cycles Calm → Normal → Lively (`MotionSpeed`: scales 1.4 / 1 / 0.65), which
  paces the pass's motion (ticket drop-in, tear-off, count flaps, progress bands); Remove
  animations and power saving still bypass it.
- The pass page is drawn in `home/SessionsHome.kt` (`home/PassLayout.kt` the fit and fixed row
  heights, `home/PassMotion.kt` the motion, `home/SessionsBoard.kt` the board behind "+N more"):
  under the clock one counts line, then waiting (orange-edged tickets, oldest first), running (rows
  with a teal progress line), finished (compact rows), and the pass never scrolls.
- The pass page's ground is the frosted print (brief fp-1, `ui/FrostedPrint.kt`): the day's print
  shrunk to 72 px across (in two steps) and box-blurred three times, once per print off the main
  thread, every pixel above luma 128/255 scaled down to it (hue kept, so snow or sky becomes a dark
  tint and muted words stay readable), drawn stretched in the ringer's grade under a dark scrim
  (`FrostScrim.Pass`) and faded in over the photograph ground with the pager's offset; VoidBlack
  lifting at the top until it is made or when there is no print. Each group (waiting, running,
  finished) sits on one plate of
  glass (`frostPlate`: `FrostGlass`, a PrintInk hairline, 12 dp corners) that draws and clips but
  adds no height, so `PassLayout`'s fit is unchanged. Muted words on the frost itself, off a plate
  (the counts line's DONE and dots, the link's line), use `FrostMute` (PrintInk at 0.7), not PrintMute. The board behind "+N more" and Settings stand
  on the same frost under the darker `FrostScrim.Page`. The docket keeps its own paper.
- The retired `front`/`Ultra` task rows are gone; a running session's subagents roll up to its
  root row, and Report parsing stays in the docket (`docs/opencode.md`).
- After a running row's title sits its live tool activity (`nowLine`: "running command", "editing
  files", "thinking", or a short status) or its project label, then its teal subagent dots.
- A running row's line under it is its progress, in one teal (`PassRun`, `ui/Theme.kt`) and only
  that: with a to-do list it is a determinate fill from the left (`done/total` before the timer,
  11 sp PrintMute), growing over 400 ms and snapping back when it shrinks, its leading edge a 12 dp
  cue that breathes while there is more to do; without one, the band laps as before but slower
  (4 s) and in the same teal. Its subagent dots are teal too. Remove animations (or power saving)
  draws the fill flat at half alpha, or the bare track.
- When crowded, finished gives way first, then running, waiting last; a "+N more" row opens that
  board, the only part that scrolls. Colours are one meaning each: orange (`PassOrange`) = answer me,
  teal (`PassRun`) = running, red (`PassFail`) = failed.
- Since you left: an unread finished row whose session has a `saidLine` shows the agent's one line
  under its title, in one muted `PassAskStyle` line (`FrostMute`), aligned with the title's edge and
  ellipsised; the pass caps it at the first two unread rows with a line. A quote never costs a row:
  `passPlan` gives a quoted row a taller height only out of slack left after the rows already
  planned, dropping the quotes (second, then first) before any waiting, running or finished row
  count — and so the "+N more" count — changes. The board behind "+N more", which scrolls, shows the
  quote on every unread finished row that has one; a read row never shows it.
- Motion: nothing moves on first load or with nothing live; the pass moves only while page 1 is the
  settled page: a ticket drops in, a fill grows or a band laps a running row, a count splits its
  flap, an answered ticket tears off, a link down freezes the pass; all of it in draw, no
  composition reads.
- RUSH: only the single oldest waiting ticket whose wait has reached 15 minutes is marked RUSH — its
  timer reads "RUSH …" and its orange edge is 5 dp rather than 3 dp.
- HOLD (focus clip): the pass header's HOLD pill holds incoming asks for this process only. While
  held, waiting tickets tuck under a dashed "CLIP · N asks held · tap to release" row (the pill
  reads "HELD · N"); non-rush buzzes pause, and only a waiting ticket past 15 minutes (RUSH) still
  buzzes through. Tap the pill or the clip row to release.
- Service.: the first time in a calendar day that live work (waiting or running) clears to none
  while the link is Ok and the board is not stale or pre-read, the pass shows "Service." for 1.6 s
  with a two-part gentle buzz; it plays only while page 1 is the settled page (never off screen),
  and the day is stored in Prefs so it plays at most once a day.
- A link down says so quietly (brief folio-off-3): while the home's link is Offline or NotAnswering,
  the counts line's slot becomes one quiet line — "Offline · last seen 4m ago" or "OpenCode not
  answering · last seen 4m ago" (just the state when no read ever landed) — the rows dim, their
  timers and ages stay at the last read, and nothing moves. A failed read that leaves the link Live
  dims nothing (only a second failure, or one with the last good read already 15 s old, says
  NotAnswering); the line goes and the timers run again when the server answers.
- The print is kept current in both styles (brief ip-1): the daily Bing fetch, the roll and the
  resume check run in Sessions style too, and switching styles neither stops nor restarts them. The
  parallax sensor is registered only while page 0 (the photo) is the settled page. On page 0,
  Sessions style shows the Pulse Rail (`home/SessionRail.kt`) in the quote's slot while the board
  has rows, and double-tap and "Next print" work as in Print style; on the pass page they do
  nothing, while triple-tap Ask, the ringer hold, the swipes (paging, Google on page 0, back on
  page 1) and the sheet all stay. While the link is Offline or
  NotAnswering the rail's rows dim like the pass's and the same one-line cue sits directly under the
  rail — with no rows, under the quote — and its marks hold still; the cue goes when the server
  answers. The rail's headline shows the first row's title, then the existing state and age caps
  line; when that row is a finished or failed session not yet read here or on the server and it has
  a kept line, the agent's own words sit between them in serif quotation marks, two lines at most
  (one at larger font sizes, none beyond 2.0x). It is the agent's own words or nothing — no made-up
  summary — and the quote goes as soon as the row is read here or on the server, opens or changes.
- A tap on the Pulse Rail opens that session's docket (`home/SessionPeek.kt`, its parts in
  `home/SessionPeekParts.kt`): a bottom sheet in the pass's look over the dimmed home — the docket
  number, the name in serif, the ticking meta line, ASKS as full-width option rows then LAST SAID.
  For a question its foot pins **Open in OpenCode** and Send; for a permission, Deny and the
  approve control (and **Open in OpenCode** sits in the scrolling request instead). Detail:
  `docs/opencode.md`.
- A hold on a session — a rail mark, the rail's headline, a pass row or a board row — skips the
  docket and opens that session in the OpenCode app (`opencode://session/<id>`), with the long-press
  buzz; TalkBack offers it as "Open in OpenCode". With no OpenCode app installed the hold opens the
  docket instead. A hold in the rail's gaps is still the ringer's.
- Home lines: the owner's agent sets up to three short quiet lines, drawn in order under the clock
  (`home/HomeLines.kt`), each a 6 dp mark (orange only for a session that needs you) and one
  ellipsised line in the docket's quiet sans style, PrintInk with the print's shadow. At font scale
  above 1.3 at most two rows, above 2.0 at most one. They are drawn on page 0 only (not on the pass
  page), and not during onboarding, while the ringer's look name or the caption shows, while a hint
  pill is pending (hints win the place), or when the list is empty. A tap records the tap and runs the
  line's action — open an app, open a matched session's docket, open an https link, or move the
  pager to the page named by `open_page:<wire>` when that page is in the layout (otherwise
  nothing) — and a right-swipe past the icon swipe threshold dismisses it without paging (under
  Remove animations it simply goes, no slide-out). The agent's quote line takes the quote's place in the quote's own styles, with its
  detail as the author; `state.quote` itself stays the daily quote.

### State owner, prefs and the ringer policy

- `HomeViewModel` is the only state owner; it composes `PrintController` for the print and one
  coordinator per concern in `data/` (`AppsRailCoordinator` fills the rail through `Ranking.fillRail`). `AppRepository` (which also reloads labels on a language or
  density change), `RingerController` and `DeviceSignals` are started once in `FolioApp.onCreate`
  and never stopped by an activity going away.
- System usage is re-read on resume at most once a minute (at once when access is granted).
- Silent stashes the user's own DND policy in `folio_dnd` SharedPreferences before writing its
  alarms+media policy, and restores it when Opagent's DND ends (Sound/Vibrate, or DND turned off
  elsewhere — checked on every ringer/DND broadcast and on resume, so it survives process death).
  Vibrate keeps the ring level there too (committed before the ring is zeroed); Sound puts it back
  when the ring reads lower (stock Android unmutes a zeroed ring at one step). The level is
  forgotten once the phone reads Sound: after a Sound that took, or when the volume keys or Quick
  Settings got there first (checked on every ringer/DND broadcast and on resume).
- A Sound the system refused keeps it.
- The look reads the DND policy in force (`consolidatedNotificationPolicy`, every active mode
  merged) and is Silent when nothing that rings gets through (calls, repeat callers, messages,
  conversations); policy-changed broadcasts refresh it.
- On Android 15+ (targetSdk 35) the platform scopes an app's policy to an implicit per-app rule, so
  the global policy is safe there; the stash is what protects Android 12–14 (the S23 is on 14+, so
  on 14 it matters).
- Setting the ringer to normal/vibrate always exits DND (platform behaviour).
- Prefs are a single JSON blob in DataStore (`PrefsStore`). A store file that can't be parsed starts
  over empty instead of crashing Home; a blob this build can't wholly read keeps every field that
  still reads, and the blob itself is kept as `prefs_json_bad` (removed with the Jev key).

## Touch contracts

Day is available with a configured hub or Health Connect. The home place profile can put it
first right of the print. With a routine, Day is appended if missing from the page order
so notifications can open it even on cold start. Back returns home.
Scroll vertically; tap anywhere on a routine row to toggle it through the same local store and
hub queue as a reminder. Day reads 14 nights on opening, in the routine zone. The seven dots
run oldest first and appear only with seven known nights; a start up to 15 minutes after
the configured bedtime counts (default 22:00 without a routine). Connect Health opens Settings › Health.

Gym is available with a configured hub. Back returns home. Scroll vertically, hold a stepper
to repeat, tap a logged set to edit or swipe it left to delete (three seconds to undo).
An open workout keeps the visible page awake. The rest timer buzzes only on screen.
The plan is cached in `hub_gym.json`; pending events replay in queue order by workout,
exercise and set number. Finish requests immediate sync and an optional Health Connect copy.

With Settings › Hub connected, swipe right from the print for Notebook instead of Google.
Swipe left or Back to return. The note list scrolls; Write and Hold to record replace the dock.
The first hold asks for microphone permission (again if a temporary grant expires).
Hold again to speak, release to save. Recording
stops on leaving the page or losing focus, or after ten minutes. Less than a second of audio
is discarded. Tap a saved note to read it; Delete gives three seconds to undo.
The Print and Sessions gestures below describe the layout without a hub.

### The app sheet, the grid and the rail

- Swipe up on wallpaper/rail: app sheet follows the finger (layout/draw only — do not read
  `SheetPull.px` in composition).
- Three rests — closed, peek (~two rows of most-used, thumb zone), full. A swipe from idle lands on
  peek (one the system takes over for Home or Recents settles closed); a second pull or a drag past
  peek opens the full grid, which then scrolls.
- The grid is most-used first (habit score, last use within 30 days only as a tie-break), then
  unused A–Z in the phone's language. Pull down from the top of the grid to the peek; a hard fling
  down closes. Back steps full → peek → closed; on the idle print Back does nothing.
- Home (or the home gesture) from Opagent's Settings returns to the print. Other home screens are
  hidden from the grid and the rail (search still finds them) via `HomeApps`; Settings' FallbackHome
  doesn't make Settings one.
- With usage access, recent system opens (arrivals in an app, read from activity resumes as far back
  as Android keeps them: about ten days, as Settings › Better ranking says) are the record, so
  Opagent's own stamp isn't added on top of a launch the system logged. Back-to-back resumes of one
  app (a splash screen, then its main one) are one open; Opagent's own resume in between starts a new
  one. On Android 15+ the system hands over only the resumes. Opagent's own launches fill in for apps
  the system didn't log, for older days, and since the last read. Without it, only launches from
  Opagent.
- An app paused by an app timer, Focus mode or an admin is drawn faded; a tap on it shows the
  system's "App paused" and isn't an open.

### Icons, the long-press menu and hiding

- Swipe an icon right (rail or drawer) to hide that package from the home screen. Settings → Hidden
  apps to unhide. Search still finds hidden apps.
- Long-press a sheet or search icon: a small menu by the icon (just above it, or below when the top
  is too near; clear of the bars and the keyboard) with up to four of the app's own shortcuts
  (manifest ones first, then dynamic ones, each by the app's rank, enabled only), then App info as
  the last row. App info is alone when the app has none or Opagent isn't Home, since only the Home app
  may read shortcuts.
- A tap on a shortcut starts it and counts as an open of that app (Opagent's own launch, as a tap on
  its icon), and closes the menu, search and the sheet. App info leaves the sheet or search as it
  was. A touch off the menu as it lifts (it reaches nothing underneath; one the system takes, an
  edge Back or Home swipe, is left to that Back or Home, so a Back swipe closes only the menu), Back
  (before the sheet's or search's own), Home, typing a new search, or the sheet or search going away
  closes it.
- A drag never opens it: the sheet, the grid or swipe-to-hide taking the finger cancels the hold,
  and so does a press that travels past touch slop any other way (a slow slide left, a pull that
  leans sideways first). Tap, swipe-to-hide and drags are unchanged. Rail long-press is still pin
  (it buzzes when the hold registers; a roll under touch slop as the finger lifts is still a hold);
  dragging reorders, following the finger in right-to-left layouts too. Settings › Advanced › Reset
  pins fills the four slots from use again.

### Swipe down

- Swipe down (idle): Android notification shade, not search. A press that travels past four touch
  slops, any way, is a drag and never a long-press, so a slow pull never also cycles the ringer
  (whichever way its first few dp leaned).

### The print's swipes and the two pages

- Print style (one page): swipe left on the idle print opens the chosen AI app; swipe right opens
  Google Search. Icon swipe-right still hides.
- Sessions style (two pages, brief b5): swipe left on page 0 (the photograph) opens the pass page;
  swipe right on page 0 opens Google Search; swipe right on page 1 returns to page 0; swipe left on
  page 1 does nothing. Ask is still reachable by triple-tap and by long-pressing Search (and by
  swipe left in Print style). A finger swipe follows the finger; Back returns from page 1 to page 0
  after the overlays and the sheet; the Home button returns to page 0, except while a password is
  refused, when a start opens on the refused line's page 1. Paging is off while the sheet is off
  its rest or any overlay is open; a mostly vertical drag on either page still pulls the sheet or
  shade, and a home-line row's right-swipe dismiss and a dock icon's right-swipe hide do not page.
- A flick short of the 18% swipe counts only with 48 dp of travel its way, so backing out of a half
  swipe right never counts as a swipe left. A swipe that starts in the print's outer ~30 dp on
  either side (the system Back strips under gesture navigation) is system Back, not a print swipe:
  Opagent claims no gesture exclusion there, and Back on page 0 (or the idle print) does nothing.

### The pass's waiting tickets

- Swipe-to-answer: a waiting ticket with a simple single-question form (a Yes/No Boolean, or one
  closed-choice Text question without custom free text, answerable and not frozen) can be swiped
  right for its primary answer (Yes, or the first option) or left for No when the field is
  Boolean; the drag previews the answer and fires at 36% of the ticket's width.
- A completed swipe hides the ticket and queues the answer for 3 s behind "Sending “<label>”… ·
  UNDO"; UNDO cancels and sends nothing. After 3 s one form reply is sent with the fingerprint
  shown; permissions and multi-question, free-text or malformed forms never swipe. Detail:
  `docs/opencode.md`.

### Bing prints and Your photos

- Double-tap print: next Bing + next quote; on Your photos, the next of them (round again after the
  last; no caption, and the quote stays the day's).
- Bing archive is idx 0 and 7 (Bing serves nothing new past idx=7) across the local market, en-GB
  and en-US — roughly 15–30 unique UHD prints, picked at random, never the current or previous one,
  and none of the last ten while unseen ones remain.
- The first print (and onboarding's Today's Bing print) is today's: the local market's newest. First
  unlock after midnight quietly fetches a new Bing if the current print is Bing, or shows the next
  of Your photos, offline, if it is one of them (a single local photo stays). The fetch waits while
  the phone has no network and runs once when one comes back; after a failure with a network it
  waits 30 minutes, or the next network change, so a resume inside that window asks nothing. The
  network coming back runs the same check, so it can also advance Your photos after midnight
  without a resume. Caption fades after two seconds.
- With no network, a double-tap whose next print would come from Bing says "No network" on the
  print for two seconds instead of asking; with a network it tries as ever, ignoring that wait.
  Settings › Bing print gives no such feedback (its row has a fixed subtitle), and on Your photos a
  double-tap still advances the roll offline, with no caption.
- Settings → Previous print restores the one before; a Bing or one of Your photos brought back
  counts as today's print (and the roll goes on from it). Choose photo, Your photos and Previous
  print wait for a print change already on its way instead of being dropped; a second Previous tap
  while one is on its way does nothing, so a double tap doesn't swap back.
- A photo that can't be read says so where it was picked (Settings › Choose photo, Settings › Your
  photos, or onboarding).

- Settings › Your photos: the system photo picker (`PickMultipleVisualMedia`, images only, up to 30,
  numbered in the order picked where the picker can). Google Photos is in it when it's the picker's
  cloud app. Each photo is decoded and cut as Choose photo's is (upright, shrunk to just cover the
  print, only its cover window kept, JPEG q92) into `files/roll/`; picker URIs are never kept, and
  Opagent declares no broad storage permission.
- Progress and the outcome show under the row until the print next changes ("Adding 3 of 12…",
  "Added 11 photos, 1 couldn't be read"); a photo that can't be read is skipped.
- Two or more photos are a roll, which becomes the print (the first, today). One alone is a print of
  its own, as Choose photo makes.
- Settings › Bing print leaves the roll for Bing (while on the roll the row says "Back to Bing's
  prints"). Previous print can still go back to it; once neither the print nor the previous one is
  from the roll (after the next daily Bing, say), its files are deleted.
- Choose photo replaces the roll. A new roll deletes the old one's files, and an import a kill cut
  short is tidied on start.

### Charge oval

- Plug in: hairline oval around the clock. Green on Sound. At 100% the oval is closed. Same oval
  when unplugged and charge is 15% or below (PrintInk, not green).

### Now playing

- Now playing on home is prev / play / next above the rail, always visible — no album art. Skip
  glyphs are thin strokes in PrintInk with a hard shadow.
- Tap play to pause anything under way (buffering or skipping too), to resume a paused player, or to
  start Spotify if nothing is playing: Spotify's own session plays when Opagent can see one, otherwise
  Opagent sends Spotify its play button and opens it; never a system-wide PLAY, which could resume
  another app. Long-press opens the player's own screen (Spotify when there is no player), with
  Android 14+'s opt-in to start it from the background.
- Prefer Spotify if several sessions are active. Never mirrored in right-to-left languages. Once the
  sheet rises over the faded strip, taps there are the sheet's.
- Notification access (`Settings › Now playing`) lets Opagent see Spotify's session (the onboarding
  walk finds Opagent, switches it on, Back). Android 13+ greys the switch out for an APK installed
  from a browser or file manager: Settings › Apps › Opagent › ⋮ › Allow restricted settings first.

### Clock

- Clock tap does nothing. Clock long-press → Settings → Choose photo for a local print. With
  Settings › Show clock off, the clock keeps its slot, invisible, and its long-press (there it is
  Settings, not the ringer); TalkBack finds it there as Settings.

### The ringer hold

- Long-press the print, the quote or the session rail: cycle Sound → Vibrate → Silent (applies the
  real ringer immediately, then the print develops). Vibrate buzzes. Hardware ringer still drives
  the look.
- On the pass the develop has no sharp print to grade, so it washes the pass's ground instead (the
  frost itself takes the new grade once the ringer has moved): a PrintInk
  circle from the finger (a tenth at its strongest, a hairline ring at its edge) that is gone by the
  end of the same 580 ms; a hardware or Quick Settings change draws no wash. In both looks the date
  line under the clock ends " · Vibrate" or " · Silent" in PrintMute until the ringer moves, and
  nothing extra on Sound.
- Silent mutes calls and notifications, not media. Silent without DND access shows a hint; a Silent
  the system refused that way keeps its look and hint only until the ringer moves. Long-press the
  clock is Settings, not the ringer.

### Home lines

- A row's tap and right-swipe are its own: a tap on a row never counts toward the print's
  double/triple tap, a long-press on it does nothing (no ringer), a right-swipe dismisses the row
  and never opens Google, and a mostly vertical drag starting on a row still reaches the sheet pull
  or shade. Hints sit under the clock and win the place over the rows.

### Quote and clock type

- Quote sits above the clock: 16sp serif, up to three lines, PrintInk, hard drop shadow (1.2 dp, no
  blur). Clock and date use the same ink and shadow so they read on the print. Clock cluster is not
  rasterized while idle. The date keeps the house order in English ("Thursday, August 27") and the
  language's own order elsewhere. The Silent and now-playing hints sit under the clock cluster,
  never over the quote.

### Accessibility

- TalkBack, Switch Access and Voice Access get home's gestures as accessibility actions; no touch
  changes for them. The actions follow the settled page.
- The print (page 0, and Print style, idle, sheet closed): Next print, Set ringer to …, Ask …,
  Open Settings; its description is "Print". The pass page: Set ringer to …, Ask …, Open Settings
  (no Next print), description "Home". Search: tap, and hold = Ask. Play/pause and the skips are
  labelled buttons; hold play = Open player.
- Each home line row is one button: its text (plus detail) as the label, a click labelled by what
  it does (Open <app>, Open the session, Open the link, Open <page> when that page is in the
  layout; none when it has no action), and a Dismiss action. Nothing ticks there, so nothing
  re-announces.
- Each rail or sheet icon is one stop: Open, Pin (rail) or Shortcuts (sheet: the long-press menu,
  whose rows are buttons named by their labels, App info last; the menu announces the app's name as
  its pane title), Hide from home. A search result's hold is Shortcuts too. No icon actions while
  onboarding, search, Ask or the pin picker covers the dock, and no playback strip under them; no
  icon actions while an app's menu covers it either.
