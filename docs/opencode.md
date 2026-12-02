# Folio — OpenCode

Folio reads the owner's own OpenCode server and, on an explicit press, answers it. This is the whole
edge: what is read, when the poll runs, the board and peek card, and the four writes.

## Architecture

### The edge, the board and the peek card

- `data/OpenCodeClient.kt` (the edge: plain-https reads of the user's own server — the active map
  and jobs every tick, the roots list every 6th tick and when the running ids change, then the forms
  and permissions of the working sessions every 3rd; Basic auth; 4 s connect / 5 s read; plus a
  peek's three GETs — and exactly four POSTs: `form/<id>/reply` and `permission/<id>/reply`, each
  only on the card's Send / Deny / approve-hold, and `/api/session` (create) +
  `/api/session/<id>/prompt`, only on Ask's Send with OpenCode chosen — each sent once, never
  retried; a lost create reply is settled by one `GET /api/session/<id>` and the client-made ids,
  and no second POST), `data/SessionBoard.kt` (pure: rules 1–9, the summary line, and the projects
  Ask offers), `data/SessionPeekData.kt` (pure: the peek's types, the text shaping, and the answer's
  building and checking), `home/SessionRail.kt` (the Pulse Rail where the quote sits),
  `home/SessionPeek.kt` (the peek card) and `data/OpenCodeApp.kt` (a session's
  `opencode://session/<id>`, the peek's button).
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
- Both values live in `Prefs`. The poll runs only while Folio is on screen — home or its Settings —
  never in the background: at once, then every 5 s; a 401 stops the reads until the Settings form
  saves a pair OpenCode accepts, and any other failure keeps the last board 60 s.
- A board row that starts needing you buzzes once per process while Folio is showing
  (`HomeViewModel.noteBuzz`), never twice for the same session until it stops needing you and asks
  again.
- A tap on the rail opens the peek card instead: the newest assistant message (markdown as plain
  text, about 1,200 characters) and, when the row needs you, the pending question form or
  permission, the three GETs again every 5 s only while the card is open.
- A question is answered on the card, field by field (chips for options, a box for free text,
  Yes/No), Send enabled only when `PeekAnswer.build` would produce a valid answer; only string,
  multiselect and boolean fields are answered — a number, `external`, hidden or conditional field, a
  constraint or a malformed option makes the whole form read-only with "Answer this one in
  OpenCode." A permission has Deny and a hold-to-approve-once (never "always"), and the approve
  control exists only when the action, resources and message are shown whole.
- A press captures the ask it showed (its id and a fingerprint of the displayed text,
  `PeekFingerprint`), re-reads that session's asks, and sends one POST only if id and fingerprint
  still match; one answer at a time app-wide.
- Outcomes: Sent / Already answered / That changed. Look again. / Not sent: OpenCode no longer has
  that. Check there. / refused(status) / couldn't tell (controls off until the card re-reads).

### What OpenCode receives while Folio is on screen

- With an OpenCode address and password in Settings, plain-https calls to that address only: the
  active map and the running jobs every 5 s while Folio is on screen, the roots list on the first
  tick, when the running ids change and every 6th, and the forms and permissions of the working
  sessions on the first and every 3rd; nothing at all until both are set.
- Answers and Ask are the only writes: Send on a question, Deny, or a full hold on approve, each
  sends one POST — the form's `answer` (option values, text, numbers, booleans as the form asks) or
  a permission `decision` of once or reject — and only after re-reading that session's asks to check
  the same form or request is still pending; a tap on approve alone sends nothing, and "always" is
  never sent.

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
- A write that never connected says "Couldn't reach OpenCode."; a status says "OpenCode refused that
  (<status>)."; a lost create reply is checked once by its id and otherwise says "Couldn't tell if
  it started. Check the rail."; a prompt refused or lost says "Started an empty session…" or
  "…couldn't tell if the message arrived…"; any 401 says "OpenCode refused the password. Fix it in
  Settings." and stops the poll only while that pair is still saved.
- "Started in <project>." holds 1.2 s, with Send gone and the field read-only, then the overlay
  closes; results only apply to the overlay instance that sent them, and the text is kept nowhere
  once it closes.

### The Pulse Rail, the peek card and its dismissal

- While the OpenCode board has rows and no ringer look is on the print, the Pulse Rail takes the
  quote's slot (`home/SessionRail.kt`): one PrintInk line `title · state · age` (a long title
  ellipsises; the state and age after it never do) and up to eight 10×30 dp capsules in board order,
  each a 48 dp touch target; a tap opens the peek card for its session (`home/SessionPeek.kt`: the
  title, `project · state · age`, what it last said, and what it is asking, with a question's fields
  answerable there — chips, a text box, Yes/No, and Send only while `PeekNeeds.of` says the builder
  would send it — and a permission's Deny plus a fill-as-it-goes hold to approve once (only when the
  whole request is shown); every control ignores a press that began in the first 350 ms, and the
  grace restarts when the asks change; the hold is decided from pointer uptimes — released on the
  chip at least 800 ms after its down — and has no click action, so TalkBack or a key can't approve;
  a field shape Folio can't answer (a number, hidden, `when`, `external`, a constraint) shows
  "Answer this one in OpenCode." instead; a form of several questions numbers them ("2 of 3") and
  marks each answered one with a tick and "optional" where the server let it be skipped, Send's
  words say what it is waiting for ("Answer N more" over the required questions, "Fix answer N" for
  a value a field can't take, "Pick an answer" or "Type an answer" on a single one) and a tap on it,
  which takes the card's grace and sends nothing, brings the question holding it up into view with a
  short buzz; a pick on one question scrolls the next into view and a fade at the card's foot says
  there is more below; each press remembers the ask it showed and sends only if that fingerprint
  still matches; its **Open in OpenCode** button opens `opencode://session/<id>` — the launch intent
  when that doesn't resolve, nothing when the app isn't installed — and it dismisses on a drag down
  (on the scrim, or on the card once its text is at the top: a nested-scroll connection takes the
  drag before the card's scroll, so with the text scrolled down it scrolls up first), a scrim tap
  after the first 350 ms (the double tap's second tap lands there), Back or Home), the line peeks at
  the first; a tap is a tap and a hold is a hold, never both, and a press on the rail is the rail's,
  never the print's taps, swipe or pull underneath.
- Working is PrintInk with a slow left-to-right sweep, needs you is the print's accent with a gentle
  pulse, failed is a PrintInk outline with a cross, finished is PrintMute fading with its age; one
  shared `rememberInfiniteTransition`, none at all when nothing is working or waiting.
- Empty board, no address or password, or no answer for 60 s: the quote exactly as before.
