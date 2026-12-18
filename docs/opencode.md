# Opagent — OpenCode

Opagent reads the owner's own OpenCode server and, on an explicit press, answers, steers or stops it —
plus one automatic, capped one-word prompt that lets the owner's own agent dress the home.
This is the whole edge: what is read, when the poll and SSE stream run, the board and its docket, the
client-MCP phone socket, the five writes and the home refresh.

## Architecture

### The edge, the board and the docket

- `data/OpenCodeClient.kt` (backed by `data/OpenCodeWire.kt` and `data/OpenCodeDtos.kt`, with the board read in
  `data/OpenCodeBoardTick.kt`, the ask and to-do helpers in `data/OpenCodeProbe.kt` and the parsers in
  `data/OpenCodeParse.kt`: unified OkHttp
  transport over plain-https — the active map and jobs every tick, the roots list every 6th tick and
  when the running ids change, then the forms and permissions of the working sessions every 3rd, with
  at most four running-insight reads on that same 3rd tick for both `todowrite` progress and live tool
  activity such as "running command" / "editing files" / "thinking"; `/api/event` SSE wakeups while on
  screen with automatic poll fallback; Basic auth; 4 s connect / 5 s read; plus a peek's three GETs —
  and five POST endpoint uses: `form/<id>/reply`, `permission/<id>/reply`, `/api/session` (create),
  `/api/session/<id>/prompt` (Ask's first prompt or docket follow-up), and `/api/session/<id>/interrupt`
  (hold-to-stop on a running docket), each sent once, never retried; a lost create reply is settled by
  one `GET /api/session/<id>` and the client-made ids, and no second POST; the create and prompt POSTs
  are also sent without a press by the home refresh, capped and switchable below — plus the quiet
  `GET /api/location` reads for the home folder), `data/SessionBoard.kt` (pure:
  rules 1–9, the summary line, and the projects Ask offers), `data/SessionPeekData.kt` (pure: the peek's
  types, the text shaping, and the answer's building and checking), `home/SessionRail.kt` (the Pulse Rail
  where the quote sits), `home/SessionPeek.kt` and `home/SessionPeekParts.kt` (the docket: the sheet in
  the pass's look, its ask blocks, follow-up reply input, hold-to-stop, and pinned action bar) and
  `data/OpenCodeApp.kt` (a session's `opencode://session/<id>`, the docket's button and a hold on a session).
- Settings → OpenCode opens an opaque form over Settings (address, password, Connect, Cancel, and
  Disconnect when either value is saved; `settings/OpenCodeConnect.kt`): Connect parses the address
  (https, host, optional port) and checks it with the typed values before anything is saved —
  `OpenCodeClient.connectCheck`, one GET of the active map: a 200 with a `data` object is Ok, 401 is
  "OpenCode refused that password.", any other status is "OpenCode answered <status>…", no answer is
  "Couldn't reach <host>…", and a 200 that isn't that shape says "That address answered, but not as
  OpenCode. Check the address." — an empty password keeps the saved one only for the same address,
  on Ok the pair is written first and the old poll is stopped only after that write ("Couldn't save
  that on the phone." otherwise), Cancel and Disconnect make a check in flight unable to save, and
  the summary after Connected comes from one best-effort read ("Connected." if it fails); the
  password typed there lives only in that composition.
- Both values live in `Prefs`. The poll runs only while Opagent is on screen — home or its Settings —
  never in the background: at once, then every 5 s while the link is Ok; a failed read backs off
  5 → 10 → 20 → 40 → 60 s; with no network at all it stops until one comes back, and a return or a
  network change reads at once (`data/LinkPolicy.kt`, pure). A 401 stops the reads until the
  Settings form saves a pair OpenCode accepts; any other failure keeps the last board, however long,
  until a read answers, a 401, or a change of server or password (brief folio-off-2).
- A board row that starts needing you buzzes once per process while Opagent is showing
  (`DocketCoordinator.noteBuzz`), never twice for the same row until it stops needing you and asks
  again.
- Native OpenCode sessions (`build`/`plan` roots with `general`/`explore` subagents) roll running
  subagents up to their root row, showing subagent dots, live tool activity (`nowLine`), and `todowrite`
  progress. The retired `front`/`ultra` child-task expansion has been removed; `SessionProtocol` Report
  parsing remains active in the docket for any session.
- `data/BoardStore.kt` keeps the last good board in `filesDir` (`board.json`: schema, the server's
  normalised URL, the read's wall clock, the home style, the rail rows and the pass's three groups,
  including optional task status and owner-step lines and the finished row's one-line `saidLine`,
  never a password). The ViewModel loads it
  synchronously at init alongside one read of the prefs, so
  the first frame is this server's board in the current style, and writes it atomically through one
  serial writer off the main thread after a read that changed the board or moved the clock 5+
  minutes; a 401, a damaged file, or a change of server or password deletes it (a save older than
  that change is dropped), and a board under another server, or under a schema this build doesn't
  know, is ignored (brief fl-1/fl-1b). The saved rail is rewritten when a row is read here, so a
  cold start never quotes (or shows a failed row) the owner already read.
- A tap on the rail opens that session's docket instead: a bottom sheet in the pass's look over the
  dimmed home. A hold on a mark, the headline, a pass row or a board row skips the docket and opens
  the session in the OpenCode app (`OpenCodeApp.open`, the docket button's own route), marking a
  finished run seen; with no app it opens the docket.
  REPORT replaces LAST SAID when the newest assistant message contains a recognised Report: Your
  step, Done, Reach it and Deployed, when present, as plain text (up to 300 characters each).
  ASKS YOU shows numbered questions from a needs-owner message if no form is shown.
  Otherwise LAST SAID shows the message as plain text (about 1,200 characters). Pending question
  forms and permissions still appear above this section under ASKS when the row needs you. The
  three GETs repeat every 5 s only while the sheet is open, never once it is closed or Opagent is
  off screen.
- A question is answered on the docket, field by field (a full-width row per option, a box for
  free text, Yes/No), Send enabled only when `PeekAnswer.build` would produce a valid answer; only
  string, multiselect and boolean fields are answered — a number, `external`, hidden or conditional
  field, a constraint or a malformed option makes the whole form read-only with "Answer this one in
  OpenCode." A permission has Deny and a hold-to-approve-once (never "always"), and the approve
  control exists only when the action, resources and message are shown whole.
- A press takes its answer at touch-down from the ask it showed (its id and a fingerprint of the
  displayed text, `PeekFingerprint`), re-reads that session's asks, and sends one POST only if id
  and fingerprint still match; one answer at a time app-wide.
- Outcomes: Sent / Already answered / That changed. Look again. / Not sent: OpenCode no longer has
  that. Check there. / refused(status) / couldn't tell (controls off until the docket re-reads).

### What OpenCode receives while Opagent is on screen

- With an OpenCode address and password in Settings, plain-https calls to that address only: the
  active map and the running jobs every 5 s while Opagent is on screen and the link is healthy — a
  failed read backs off 5 → 10 → 20 → 40 → 60 s, and with no network at all the poll stops until one
  comes back (a return or a network change reads at once) — the roots list on the first tick, when
  the running ids change and every 6th, the forms and permissions of the working sessions on the
  first and every 3rd, and on that same first-and-every-3rd cadence at most four todo reads (the
  newest assistant messages of a running root whose `time.updated` moved since its last read, one
  or two GETs each, cached per session id). On that same probe cadence, for at most the four newest
  finished unread roots (inside the unread window, not seen here or viewed since they finished), at
  most two quiet GETs of the newest assistant message (`?type=assistant&limit=1&order=desc`), each
  cached once per root id and finish time as a line or nothing (a failed read is retried on at most
  two later passes, then cached as nothing); nothing at all until both are set. The only paths sent
  are the picked project's directory in the session create (or, for the home refresh, the home
  folder), alongside Opagent's own client-made id, and — while phone tools are on — each attached
  project directory and the home folder when its refresh is on in its client-MCP socket's
  `location[directory]` query, plus the two quiet `GET /api/location` reads that find and check the
  home folder, retried at most once a minute while either answer is unknown.
- GETs per tick, on top of the two every tick already costs:

  | Tick | GETs |
  |---|---|
  | Ordinary tick (every 5 s) | active map, jobs — 2 |
  | Roots refresh (first tick, running ids changed, every 6th) | + roots list — 1 |
  | Probe tick (first tick, every 3rd, after an answer) | + forms and permissions for up to 8 sessions (2 each), plus up to 4 todo reads (a 5-message page, then a 20-message page under a 4 MiB cap when the newest completed `todowrite` isn't in the first), plus up to 2 said-line reads of the newest assistant message for unread finished roots |

  Parent-edge lookups (at most 8 GETs) and an ask's one timestamp GET ride the same gate; at most
  four requests are in flight at once.
- The writes are five POST endpoint uses, each sent once, never retried: a form reply (`answer`), a
  permission reply (`decision` of once or reject — never "always"), a session create, a prompt
  (Ask's first prompt or a docket follow-up), and an interrupt (hold-to-stop). Every one of them is
  on a press EXCEPT the home refresh: the session-create and prompt POSTs are also sent without a
  press by "The agent dresses the home" below, which is off its own switch in Settings › OpenCode ›
  Phone tools, sends only the one word `refresh`, and is capped at 24 a day and one in flight. A
  form reply or permission decision is sent only after re-reading that session's asks and only if
  the same form or request id and shown-content fingerprint still match; a tap on approve alone
  sends nothing. A docket follow-up or hold-to-stop sends directly once the same card is still open
  and the same server pair is still saved; one answer at a time app-wide.
- Swipe-to-answer on the pass is that same form-reply POST: a simple single-question waiting form
  (Yes/No Boolean or one closed-choice Text field, no custom text, answerable, not frozen) can be
  swiped right for the primary answer or left for No; it waits 3 s behind "Sending “<label>”… ·
  UNDO" before one reply leaves, re-read with the fingerprint shown; UNDO sends nothing.
- The docket's "Reply to session…" field and Send appear for a non-waiting session (running or
  finished) when its read hasn't failed; Send sends one prompt POST with the trimmed text and
  shows "Sent." / "Session is no longer active." For a working session with no ask pending,
  **Hold to stop** is an 800 ms pointer-uptime hold (same armed grace and anti-slip rule, no click
  action so TalkBack or a key can't stop it, says "Stopping…" while in flight) that sends one
  interrupt POST and says "Stopped." / "Already idle."
- A docket that shows the follow-up field offers up to three reply chips above it while the
  field is empty: learned lines first, then the seeds “Continue” and “Yes, go ahead” until three
  are learned; typing hides the row, clearing brings it back, and a waiting question or
  permission docket has none. A tap never sends at once: chips and field give way to the 3 s undo
  bar (“Sending “<line>”…  UNDO”), and when it lapses the line follows the Send button's own
  follow-up POST, guards and notices. UNDO, closing the docket or a card changed to another
  session cancels; a press during the docket's first 350 ms does nothing.
- Only a follow-up that comes back Sent is learned, and only on the phone: one line of 1–60
  characters, trimmed, matched case-insensitively with the first-typed casing kept, send times
  kept 30 days, at most 24 lines (least recently sent dropped). Chips are lines sent at least
  twice, scored 7-day sends ×4 plus 30-day sends, ties to the most recent send, top three. Form
  answers, permissions, stop and Ask are never learned, and nothing on another outcome is.
  Settings › Advanced › Clear reply chips shows how many lines are kept and clears them.

### Phone tools

- With the owner's OpenCode saved, Opagent can offer the owner's agents phone tools that mostly
  read, plus two that change Opagent's own settings and layout through an allowlist. On by
  default: Settings › OpenCode › Phone tools has a master switch (on) and one switch
  per tool (on); a tool is off only when its switch is turned off. A tool that needs an Android
  permission asks for exactly that list when its switch is turned on, stays off if that is refused,
  and is neither listed nor callable until granted. When the master is on and any switched-on tool
  lacks a permission, an "Allow all" row at the top of the list asks for every missing permission of
  those tools in one request. Under the list, Usage access and Notification access rows open the
  system pages while either special access is missing (`apps` needs usage access; `notifications`
  and `media` need notification access). Tapping a row that says it needs a permission asks again;
  when Android will no longer show the dialog, it opens the app's App info page instead. The tools
  are `status`, `location`, `calendar`, `notifications`, `clipboard`, `apps`, `settings`,
  `media`, `screen`, `home_show`, `home_read`, `settings_set` and `layout_set`, described below.
- The socket is `GET /api/experimental/client-mcp?name=phone&location[directory]=…` upgraded to a
  wss WebSocket on the saved server with the saved Basic pair (`OpenCodeClient.openClientMcp` over
  the `data/OpenCodeWire.kt` transport).
  OpenCode is the MCP client and the phone the MCP server: one JSON-RPC 2.0 message per text frame
  (`initialize`, `ping`, `tools/list`, `tools/call`; notifications get no reply; Opagent sends
  `notifications/tools/list_changed` when the offered list changes). The tool list is read fresh on
  every frame, so a switched-off or unpermitted tool is never listed or callable.
- A socket is open only while Opagent is on screen with a live OpenCode link, the master switch is
  on, at least one tool left on has its Android permissions, and there is a recent project
  directory. Leaving the screen, a link failure, a 401, a server or pair change, switching the
  master off or switching off the last usable tool closes every socket and stops reconnecting.
- One socket per recent project directory, four at most (`SessionBoard.projects`: unarchived roots
  newest first, one per directory, worktrees and `/tmp/` skipped). When the home refresh is on and
  the home folder exists, that folder is attached first in addition to the recent projects, so five
  sockets at most (the home folder plus four projects). A client-MCP server attached under a
  directory is visible only to sessions in that directory, so a session in another directory would
  not see the phone.
- Failures and server closes reconnect on the poll's back-off ladder (5 → 10 → 20 → 40 → 60 s; a
  socket that stayed up 30 s or more resets it). HTTP 401/403 (`refused`) and 404 (`unsupported`)
  stop that link for good and show on Settings' Phone tools row ("OpenCode refused the connection" /
  "this OpenCode has no phone tools yet").
- Only each tool's name and last call time are stored, in `Prefs` (`phoneToolsEnabled`,
  `phoneToolsOff`, `phoneToolReads`; the 2.10.0 `phoneTools` / `phoneToolsOn` keys are ignored, so a
  phone that saved "off" under 2.10.0 comes up on). Arguments and results are never logged,
  telemetered or stored, except the lines an agent sends with `home_show`, kept on the phone to be
  drawn (see Home lines below), and the change log `settings_set` and `layout_set` keep (setting
  names and app labels only; see Changed by an agent below).
- `status` (no arguments, no permission) returns JSON with the fields the system gives up: `time`
  (local ISO offset time), `zone`, `battery_percent`, `charging`, `ringer` (`sound`/`vibrate`/
  `silent`), `network` (`wifi`/`cellular`/`other`/`none`), `screen_on`, `app_version` (Opagent's
  version), `model`, `android` (release), `font_scale` and `dark_mode`; a field the system won't
  answer is left out.
- `location` (no arguments; `ACCESS_COARSE_LOCATION` + `ACCESS_FINE_LOCATION`) returns `latitude`,
  `longitude`, `accuracy_m`, `age_s`, `provider`, `fresh` and `speed_mps` when the fix has it. It
  reads the platform `LocationManager` with a 10 s limit and falls back to the last known fix
  (`fresh: false`); the age is always given. No geocoding and no request of its own.
- `calendar` (`hours` 1–72, default 24; `READ_CALENDAR`) returns `now`, `hours` and up to 20
  `events` from visible calendars: `title`, `start`, `end`, `all_day`, `location`, `calendar`. No
  attendees or descriptions.
- `notifications` (no arguments; needs the notification access Settings › Now playing grants)
  returns `count` and up to 20 `notifications`, newest first: `app`, `title`, `text` (200
  characters each), `posted`. Opagent's own, ongoing, group-summary and secret notifications are
  skipped. Nothing is kept: the listener only hands over what is in the shade at that moment.
- `clipboard` (no arguments, no permission) returns `text` (2,000 characters at most) and
  `truncated`. A clip marked sensitive is refused, never returned.
- `apps` (no arguments, no permission; needs usage access for `today` and `last_app`) returns
  `pins` (up to four dock apps: `label`, `package`), `most_used` (up to 20 apps by Opagent's own
  usage ranking: `label`, `package`, `opens_7d`, `opens_30d`, `last_opened` ISO), `hidden_count`
  and `installed_count`; with usage access also `today` (up to 15 apps, largest first: `label`,
  `package`, `foreground_min`) and `last_app` (`label`, `package`, the most recently used app other
  than Opagent). Labels come from Opagent's app repository.
- `settings` (no arguments, no permission) returns Opagent's own settings as a flat JSON object:
  `home_style`, `motion_speed`, `show_clock`, `ask_provider`, `automatic_updates`, `pass_held`,
  `diagnostics`, `open_code_connected`, `jev_key_set`, `phone_tools_on`, `phone_tools_off`, `pins`,
  `hidden_apps` and `photos_count`. The OpenCode address and password, the OpenRouter key and any
  token are never returned.
- `media` (no arguments; needs the notification access Settings › Now playing grants) returns
  `playing` (boolean), `app`, `title` and `artist` when known, or `{"playing": false}` when no
  session is active; without the access it returns an error ("Notification access is off for
  Opagent.").
- `screen` (no arguments, no permission) returns a JPEG of Opagent's own window (longest side
  1,280 px, quality 70) as MCP image content, with one line naming what is showing (`home_print`,
  `home_pass`, `docket`, `settings`, `onboarding`, `safe_mode`) and its size. It cannot see other
  apps, needs no permission, and the picture is never written to disk.
- `home_show` (`lines`: array of line objects, at most six kept; no permission) replaces the
  owner's home lines with the set and returns `accepted`, `shown_now`, `dropped` (index and
  reason) and `notes`. Each line has `kind` (`nudge`, `quote`, `session`, `weather` or `info`),
  `text` (one line, 80 characters at most), optional `detail` (120 characters, a quote's author),
  optional `action` (`open_app:<package>`, `open_session:<session id>` or `open_url:<https url>`),
  optional `priority` (0–100) and an expiry (`expires_at` ISO-8601 with offset or Z, or
  `ttl_min`; default 120 minutes, clamped to between 1 minute and 24 hours from now). Text and
  detail are trimmed and their whitespace collapsed, and cut with an ellipsis when over-long; an
  unknown kind rejects the line and a bad action is dropped with a note. An empty array clears
  the set. It only stores lines: it opens nothing and performs no action.
- `home_read` (no arguments, no permission) returns `now`, `current` (each line's `id`, `kind`,
  `text`, `detail`, `action`, `priority`, `expires_at` and `state`) and `recent` (the last tapped
  or dismissed lines with `state` and `at`) so the agent can see what is showing and what was
  tapped or swiped away.
- **Home lines.** The lines are kept on the phone in `filesDir/tidbits.json`: up to six current
  lines and the last twenty tapped or dismissed, kept 48 hours. The print draws up to three lines
  and one quote, loaded synchronously at start so the next unlock draws them at once; expired
  lines drop off by themselves. A line dismissed on the home cannot be re-sent for 24 hours (its
  same id stays dismissed). Line text, detail and action never reach logs, telemetry or prefs.
- `settings_set` (`key`, `value`: string or boolean; no permission) changes one allowlisted
  Opagent setting per call and returns `key`, `from`, `to` and `changed` (`changed: false` is not
  an error). The allowlist is `home_style` (`print` or `sessions`; `sessions` is refused with a
  plain sentence until an OpenCode server is saved), `motion_speed` (`calm`, `normal` or
  `lively`), `show_clock` (boolean), `ask_provider` (the name of an installed provider the
  Settings › Ask row offers; anything else is refused and lists the valid names) and `pass_held`
  (boolean). Never settable by any tool, now or later: the OpenCode address or password, any key,
  `automatic_updates` and anything under Updates, diagnostics, the phone-tools master switch and
  per-tool switches, and every home-refresh field (`homeRefresh`, its counters and timestamps) —
  a tool that could write a refresh counter would defeat its cap. Each key is its own branch
  calling the same setter as Settings and the hub; the tool writes no prefs itself.
- `layout_set` (`pins`, `hide`, `unhide`, all optional, at least one; no permission) changes the
  dock and hidden apps. `pins` is exactly four installed, launchable package names from Opagent's
  app repository, in order, with no duplicates; `hide` and `unhide` are arrays of installed
  package names. A package cannot be both pinned and hidden in the same call (or left pinned while
  hidden). Everything is validated first; an invalid request changes nothing and returns an error
  naming each problem (unknown package, not four pins, duplicate, pinned and hidden, or in both
  hide and unhide). On success it returns `pins` (the resulting dock), `hidden_count` and
  `changed` (`pins`, `hide:<package>`, `unhide:<package>`).
- **Changed by an agent.** Every successful `settings_set` or `layout_set` change appends one
  entry to its own DataStore (`folio_agent_changes`): time, tool, a short human line (`motion →
  calm`, `dock: WhatsApp, Chrome, Camera, Spotify`, `hid Facebook`) and what undo needs (the
  previous value, or the previous slots and hidden packages). The last twenty are kept. Settings ›
  OpenCode › Phone tools shows the five newest under "Changed by an agent" (Show all expands in
  place), each with its time and an Undo action: undo restores exactly the previous value through
  the same setters and marks the entry undone, once; it adds no new log entry. Lines carry setting
  names and app labels only, never session content, and nothing in the log reaches logs or
  telemetry. A change that makes no difference (`changed: false`, or `layout_set` with nothing
  changed) logs nothing, and a failed change logs nothing.

### The agent dresses the home

- The owner's own agent lives in the folder `<server default directory>/opagent-home` (found by one
  quiet `GET /api/location` per client; its existence is checked once per link start with a second
  `GET /api/location?location[directory]=…` — a 200 naming the folder means present, a 404 absent
  (kept until the next link start), any other status unknown; while unknown each read retries at
  most once a minute, and the read runs concurrently with the board tick's own reads and never
  delays them, shown in Settings until the next link start). Whenever Opagent is on screen with a
  live link,
  phone tools on, `home_show` usable, the refresh switch on and that folder present, the folder's
  client-MCP socket is attached first so the agent can reach the phone's tools.
- Each time a board read lands while on screen, and that folder's socket is connected right now,
  the phone checks the pure `HomeRefreshRules.due`: nothing running, fewer than 24 refreshes sent
  today (local day), and the last sent at least 30 minutes ago — across a local-day change and a
  clock set back too (a stored send time more than 24 hours ahead of now is treated as never sent).
  A refresh counts as running from the send until `home_show` stores a newer line or three minutes
  pass, judged by elapsed time so a day change cannot skip it; one in-flight guard prevents two at
  once, and no failed or uncertain send is retried in the same pass. Its prompt is exactly the
  single word `refresh` — no phone data goes in it; the agent reads the phone through the tools and
  answers with `home_show`.
- A new session for each refresh: every refresh creates a session in the home folder and sends it
  the one prompt (`ask`: create + first prompt); no session id is stored or followed up on.
  Counters are persisted before the request is sent; a 401 follows the usual refused-password path.
  Session ids and the folder path are never logged; telemetry carries only a name and a
  result/status. The home agent's sessions (directory equal to or inside the home folder) are
  dropped at intake in the board tick, before any probe, to-do or said-line read is chosen, and
  remembered on the client so later ticks drop them without any GET; they appear nowhere: not the
  board, rail, pass, "+N more", Since-you-left lines, needs-you buzz or Ask's project chips. The
  server is expected to archive the home agent's finished sessions (the folder's `archive-old.sh`
  on a 10-minute automation), because unarchived ones occupy rows of the 40-row roots read before
  the phone skips them. Without that housekeeping, up to 24 a day would push real sessions out of
  the list. The
  switch is Settings › OpenCode › Phone tools › "Agent dresses the home"
  (on by default); with it off, phone tools off or no folder, nothing is sent and the folder is not
  attached, and with `home_show` off nothing is sent either.

### Ask with OpenCode chosen

- With OpenCode chosen, an address and password saved and the last board read Ok, it also shows up
  to four project chips and Send.
- The chips are `SessionBoard.projects`: the unarchived roots read, by their last update, one per
  directory, worktrees (`/.claude/worktrees/`) and `/tmp/` skipped, labelled by the last path
  segment (or "<parent>/<last>" when two match); the first is picked when the overlay opens and an
  explicit pick is never swapped for another (a dropped pick asks to be picked again).
- Send carries a ticket — the board's address and password, the directory and the overlay's open
  token — and the ViewModel sends nothing unless that pair is still saved, OpenCode is still the
  chosen app and the directory is still offered ("OpenCode's address changed. Open Ask again."),
  then one create in the directory and one prompt with the typed text (the server's default agent),
  each once.
- The server's own default agent and model run the new session. What the overlay says on failure:
  "Couldn't reach OpenCode." (nothing was created); "OpenCode refused that (<status>)." (nothing
  was created); "Couldn't tell if it started. Check the rail." (the create's reply was lost and one
  read by its id couldn't confirm it); "Started an empty session in <project>; OpenCode refused the
  message (<status>)."; "Started an empty session in <project>; the message didn't go."; "Started in
  <project>, but couldn't tell if the message arrived. Check the rail."; and "OpenCode refused the
  password. Fix it in Settings." (any 401, stopping the poll only while that pair is still saved).
- No projects yet shows "Open OpenCode to start a session."; a pick that drops off the list asks
  "Pick a project again."; a server changed since the overlay opened says "OpenCode's address
  changed. Open Ask again." With nothing typed, the "Open OpenCode" suggestion chip (or swiping left
  on the print) still just opens the app.
- "Started in <project>." holds 1.2 s, with Send gone and the field read-only, then the overlay
  closes; results only apply to the overlay instance that sent them, and the text is kept nowhere
  once it closes. The rail shows the new session by its usual rules once it is working.

### The Pulse Rail, the docket and its dismissal

- While the OpenCode board has rows and no ringer look is on the print, the Pulse Rail takes the
  quote's slot (`home/SessionRail.kt`), laid out as the quote and its author are (brief fp-2): the
  first row's title in the quote's serif on a line of its own (ellipsised only when it alone is too
  long), then a caps line in the author's place, `FAILED · 9H AGO` / `WORKING · 12M` /
  `NEEDS YOU · 4M` / `FINISHED · JUST NOW`, its state word in the mark's colour; then up to eight
  marks in board order (brief rail-3): solid 14 dp strokes, 1.8 dp with the playback glyphs' round
  caps and hard drop, 14 dp down a 24×48 dp touch target, so they sit just under the headline.
  Failed is `PassFail` red and still, needs you the wallpaper accent pulsing, working teal in the
  sweep, finished PrintInk at 0.7 fading with its age. The old 10×30 dp filled capsules were the
  pause glyph when two stood together, and 2.7.2's failed mark broken in the middle read as two
  marks (three failures looked like six), so a mark is one unbroken stroke. A tap opens
  that session's docket from its mark, and the headline peeks at
  the first.
- A failed row leaves the rail once it has been read — its docket opened in Opagent, or the session
  viewed in OpenCode — not only when the server says viewed (`SessionRules.railShown`, the same
  seen notes the pass's finished group reads); unread, it stays its 24 h.
- The docket is a bottom sheet laid on the pass rather than a card over it: at most 88% of the
  screen, rounded top corners, the pass's paper, the home dimmed above it, a grab handle at its top
  and a ticket's orange edge only while the session needs you. It rises in 220 ms on the develop
  easing, and is simply there under "Remove animations".
- Its head is the docket number (`№ 4F2A`: four characters of the session id's own arithmetic, so one
  session always reads the same number), the session's name in serif (two lines at most), then the
  pass's own meta line — `project · needs you · waiting 7:12`, ticking as the rows do — and, under
  it, one quiet totals line read once when the docket opened (`sessionTotals`: the root's own
  tokens and cost plus its direct children's, not the children's subtrees):
  `412k tokens · $3.20 · with 2 subagents`, each part only when it is known (`850`, `4.2k`, `10k`,
  `1.3M`; `<$0.01` for a cost under a cent; the subagent count only at one or more, and `subagent`
  at one). A tree that couldn't be read falls back to the row's own tokens and cost, and to no
  subagent count; with neither, the line isn't there. Only a running or finished docket reads one;
  a waiting ticket doesn't. The last answer's line, when there is one, sits between the head and
  the perforated rule.
- ASKS comes first when the session needs you: each ask's title and description, its options as
  full-width rows (square marks for a multi-select, round for one choice), a box for free text,
  Yes/No, and a permission's action, resources and message in mono. LAST SAID follows: the newest
  assistant message as plain text, and "Reading…" while the read is in flight.
- The action bar is pinned at the foot, above the navigation and keyboard insets, so a long answer
  scrolls inside the sheet and the controls never leave the thumb's reach. For a question it holds
  **Open in OpenCode** on the left, when OpenCode is installed, and Send on the right; for a
  permission it holds Deny on the left and the approve control on the right, and **Open in OpenCode**
  instead sits in the scrolling request, under the permission's action and message.
  **Open in OpenCode** opens `opencode://session/<id>` — the launch intent when that doesn't resolve,
  nothing when the app isn't installed. A session that doesn't need you has no ask controls: it
  gets Open in OpenCode (when installed), a reply field, and Hold to stop if it is working.
- Send is enabled only while `PeekNeeds.of` says the builder would send it. A form of several
  questions numbers them ("2 of 3"), marks each answered one with a tick and "optional" where the
  server let it be skipped, and its words say what it is waiting for ("Answer N more" over the
  required questions, "Fix answer N" for a value a field can't take, "Pick an answer" or "Type an
  answer" on a single one); a tap on those words takes the grace and sends nothing — it brings the
  question holding Send up into view with a short buzz. A pick on one question scrolls the next into
  view, and a fade at the sheet's foot says there is more below.
- A permission has Deny and a hold-to-approve-once (never "always"). The approve control reads
  "Read it first" until the END of the request has been on screen, and a tap on it scrolls the
  request's end into view; then a press held on the slab for 800 ms approves once. It is decided
  from pointer uptimes — a release on the slab at least 800 ms after its down — has no click action,
  so TalkBack or a key can't approve, and leaving the slab cancels it. A request Opagent could not
  show in full draws no approve control at all: it says "Open it in OpenCode to approve." and can
  only be denied here. A field shape Opagent can't answer (a number, hidden, `when`, `external`, a
  constraint) shows "Answer this one in OpenCode." instead.
- Two 350 ms clocks, counted separately. A tap on the dimmed home closes the docket only once
  350 ms have passed since it opened, checked as the tap ends, so the double tap's second tap lands
  there without closing it. The controls ignore any press that began less than 350 ms after the
  sheet came to rest, or after the asks changed, whichever is later. Each press takes its answer at
  touch-down from the ask it showed and sends only if that id and fingerprint still match.
- It dismisses on a drag down — on the grab handle, or on the body once its text is at the top (a
  nested-scroll connection takes the drag before the body's scroll, so with the text scrolled down
  it scrolls up first) — on a tap on the dimmed home, or on Back or Home. A press on the sheet is the
  sheet's, so the dimmed home never sees it, and once the sheet is leaving all of it is inert.
- A tap is a tap and a hold is a hold, never both, and a press on the rail is the rail's, never the
  print's taps, swipe or pull underneath.
- Working is teal (`PassRun`) with a slow left-to-right sweep, needs you is the print's accent with
  a gentle pulse, failed is `PassFail` red and still, finished is PrintInk at 0.7
  fading with its age; one shared `rememberInfiniteTransition`, none at all when nothing is working or waiting.
- Empty board, no address or password: the quote exactly as before. While the server isn't
  answering, the last board stays on the rail, aged as of its last read (brief folio-off-2).
