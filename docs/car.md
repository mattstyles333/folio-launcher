# Opagent — car

The car board on the phone, and Opagent as an Android Auto media app: browse tabs, reading a session
aloud, the Call OpenCode button and the car test.

## Architecture

| Area | Where |
|---|---|
| Car board | `car/CarBoard.kt` (the screen) and `car/CarBoardPlan.kt` (pure: page and queue order, the queue's window, the paging rules, what a page says). Settings › Car opens it as a third route in the same activity — the one landscape screen — so it costs no second poll: its queue is `HomeUiState.sessionGroups` and its page is the existing peek read. Drawn from the ticker in layout/draw; nothing scrolls. |

### Car (Android Auto)

- `car/CarProbe.kt` (brief car-0: the probe — one high-importance "Car" channel, one
  `MessagingStyle` conversation from "Opagent test", the reply Action with a single `RemoteInput`
  (semantic reply, no UI, mutable `PendingIntent.getService`) and the mark-as-read Action (semantic
  mark-as-read, no UI, immutable), both as
  developer.android.com/training/cars/communication/notification-messaging requires; a reply posts
  the conversation again with the owner's own message and "Opagent heard: …", which is what ends the
  car's spinner) and `car/CarReplyService.kt` (the non-exported Service — never an Activity — that
  records the reply text and time, or the mark-as-read time, in `Prefs.carTest`).
- `res/xml/automotive_app_desc.xml` declares `notification` and `media`, through the
  `com.google.android.gms.car.application` meta-data: a sideloaded app gets no car screens of its
  own, only these doors, and only with Android Auto's developer setting "Unknown sources" on.
- Since brief aa-1 the second door is a real media app: `car/CarMediaService.kt` (a media3
  `MediaLibraryService`, declared `android:enabled="false"` in the manifest and switched by Settings
  › Car › "Android Auto app" through `CarMediaSwitch` with `DONT_KILL_APP`; off = the car can't see
  or bind it; the session and the player are built once in `onCreate` and released only in
  `onDestroy`, so a bind never re-creates a session; Off sets a `closed` flag first, then stops the
  speech, the window and the read in flight and stops the service, leaving the release to
  `onDestroy`), `car/CarBrowse.kt` (pure tree: the root's four browsable tabs — Needs you / Running
  / Finished, each with its count, and Call, one row — and one playable item per session, flat, no
  pagination, the board's own order), `car/CarLibrary.kt` (the car's own reader: one board read per
  ask capped at 5 s, the last list marked "(not live)" when a read fails or times out, a read only
  inside a request from an Android Auto controller
  (`MediaSession.isAutoCompanionController`/`isAutomotiveController` on the ControllerInfo the
  callback was given — never System UI, Bluetooth, an assistant or Opagent; a legacy MediaBrowser
  browse never calls `onPostConnect`, so nothing depends on it), each such request opening a
  2-minute activity window during which one loop re-reads every 10 s and announces a tab whose list
  changed, the loop ending by itself when the window lapses, a snapshot younger than 5 s reused,
  nothing read after the switch goes Off, the existing three-GET peek for what is played, and every
  snapshot keyed to the saved address and password so a change of server drops it and the read in
  flight) and `car/CallPlan.kt` and `car/CallButton.kt` (brief aa-2: "Call OpenCode" — the fourth
  tab, "Call", with one playable row "Call OpenCode", which presses the OpenCode app's own
  Start-call widget through the one hidden `AppWidgetHost`; the press makes a host view for the
  stored widget id, starts listening, waits up to 2 s for its RemoteViews, clicks the one call
  button (the only clickable view, or the only one naming a call — two nameless candidates click
  nothing) and stops listening again, the car's row arms the press on any set-items request naming
  it (as a session's play is, aa-1i — the car's set can arrive through media3's legacy transport
  path, whose controller package need not be Android Auto's) and presses only on the explicit play
  of that armed row (never from a set, a prepare, the add path or a queue), and anything other than
  a dispatched click asks OpenCode to open `opencode://last-session`, with the result — "Asked
  OpenCode to start the call at 14:02", or the failure and which fallback was asked (the last
  session, or only the app) — stored in `Prefs.carCall`; the row never claims the call started;
  nothing is allocated, bound or listening until Settings › Car's "OpenCode call" row is set up, its
  three steps are app → hold → Appear on top, and a hold there forgets the widget id; the bind id is
  written to `Prefs.carCallPending` and awaited before Android's consent screen opens, the result
  settles that same id, an id the widget service no longer knows is released before a fresh one is
  taken, one press runs process-wide at a time, and Off, Forget and bare mode cancel a press already
  waiting) and `car/TtsPlayer.kt` (`TextToSpeech` wrapped as a `SimpleBasePlayer`: play/pause,
  next/previous as item moves in the tab, set/add/remove/move all handled and no seek inside a
  session, audio focus for the utterance and abandoned when it ends or is lost, an utterance that
  cannot be spoken ended cleanly, and the end of a read reported as `STATE_IDLE` so the notification
  goes).
- `data/SessionSpeech.kt` is the pure wording — the subtitle line under a title and what is spoken,
  with one cleaner over every field (title, headline, option labels, action, message, subtitle):
  fences out as "code omitted", inline code kept as its plain word or said as "code", URLs as "a
  link", Unix and Windows paths as "a file", any token over 40 characters as "a long value",
  markdown stripped, the saved address, host and password scrubbed, and the utterance clipped at a
  sentence around 900 characters.
- Nothing of a session's content is logged (a failed read reports the existing content-free
  `opencode.error` event, never a title, text or URL); the only notification is the media
  notification media3 posts while a session plays, private on the lock screen with a neutral public
  version ("Opagent · reading a session"), and gone once the utterance ends or is stopped.
- In Opagent's bare safe mode the service is inert: no session, no library, no engine. The switch's
  Off asks a running service to stop (`stopEverything`) before disabling the component, and stays
  tappable when OpenCode is disconnected.
- Settings › Advanced's test row is the only caller: no notification and no timer otherwise, and its
  10 s wait runs on `CarProbe`'s process-wide scope (no foreground service, no exact-alarm
  permission), so the screen going off or the activity stopping doesn't cancel it; the wait and its
  one-at-a-time guard are `CarProbe`'s, not the ViewModel's, and it records the pending tap on disk
  first, so a restart says "The test didn't run: tap again" instead of a silent nothing.
- "Sent" is written only after `notify` returns *and* the notification is in `activeNotifications`,
  after checking the app permission and the Car channel both before the wait and at the post;
  anything else is stored as `CarTest.failure` and said in words (`Models.carTestLine`). The service
  handles reply and mark-as-read on one queue in arrival order and stops only after it drains.
- Not seen in a car, as of 2.6.7, for any of it: the car board, the Android Auto media app's lists
  and reading, Call OpenCode and the car test have not run in a car. The owner's parked check is
  the first proof.
