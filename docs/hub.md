# Opagent — the hub link

Opagent now also talks to the owner's own hub (contract `opagent-hub-contract`, v1): an always-on
mirror of the phone that holds the home lines, config and an outbox. The phone syncs in the
background with WorkManager — no foreground service — and draws the lines the hub sends.

## Notebook

Typed notes and voice recordings wait in `noBackupFilesDir/notes/`, separated by hub address.
The phone keeps AAC frames in ADTS so a process interruption doesn't strand an unfinished MP4.
It packages complete frames as MPEG-4 for upload, without re-encoding. The phone posts to
`/v1/notes` or `/v1/notes/audio`. The hub transcribes through OpenAI and
stores the transcript, not the recording. Only a 201 or 200 with the same id clears the file.
Foreground and successful sync retry with increasing delays. After seven days tap Retry.
Disconnect leaves files for that hub. No note content, audio or search terms go to diagnostics.

## Settings › Places

Confirm a current fix to set Home, Work or Gym. `folio_places` holds it until the hub echoes
the `place_set` event. Precise location allows a recent fix on resume; “Allow all the time”
also enables Play Services geofences and an unlock check. Changes queue `place` events and
request immediate sync. Place ids filter lines even with **Behave by place** off.

That switch defaults on. Geofence arrivals require a two-minute dwell. A transition sets the
ringer once, except on a return within 30 minutes or during external DND. Silent falls back
to vibrate without policy access. Manual mode changes hold; a ring cap lasts throughout
the stay, including manual Sound. Leaving restores a capped level unless lowered by hand.
An available first-right page follows the active profile.

## Settings › Hub

- **Address and token**: the hub's https address (e.g. `https://hub.example`) and the device token,
  entered in Settings › Hub and stored only in `Prefs` (`hubAddress`, `hubToken`), with one stable
  random `hubDeviceId` made on the first connect. Neither the address nor the token is returned by
  any phone tool, settable through `settings_set`, logged or telemetered; the token is sent only in
  the `Authorization: Bearer` header to that saved address (plain https, no redirects).
- **Connect**: checks `GET /health` (no token), then one `POST /v1/sync` with the typed values
  before anything is saved; only a 200 saves the pair, applies the reply and starts the background
  sync. Every failure says what happened and saves nothing: not an https address, missing token,
  refused token (401), not the hub, unreachable, no network, another status.
- **Sync now**: one foreground sync (location needs only fine permission).
- **Status line**: `Synced 3 min ago · 2 lines`, `Hub refused the token`, `No network`,
  `Couldn't reach the hub` or `Hub answered <code>`.
- **Background location**: the row asks for fine location first; once granted, a tap opens App
  info where Android's "Allow all the time" grants `ACCESS_BACKGROUND_LOCATION`. Background syncs
  include location only when that permission is granted; foreground syncs use fine location.
- **Disconnect**: cancels the scheduled work, forgets the address, token, queued events, versions,
  stored config and last status.

## Background sync

- `hub-sync`: one unique periodic WorkManager job every 15 minutes, network-connected constraint,
  exponential backoff from 30 s (the worker returns `Result.retry()` on no network, unreachable or
  a 5xx; never on 401). Scheduled whenever both address and token are saved.
- `hub-sync-now`: one unique one-shot, expedited when Opagent comes to the front (at most once every
  two minutes) and scheduled 10 seconds after a home line is tapped or dismissed.
- One sync at a time (a `Mutex` in `HubSync`). The sync is safe to repeat.

## Snapshot

Built from what Opagent already reads; every field optional, absent means unknown, never guessed:
status (`screen`, `battery`, `ringer`, `dnd`), `location` (permission rules above), `place`
(`placeSource`, the phone's current place if known), `calendar` (next 24 h, ≤ 10, titles and times only),
`notifications` (grouped by app and conversation title, `since` and `count`, **no message,
subject or notification text**, ≤ 20), `media` and `health` (today and yesterday only when Health
Connect is available and every read is granted; background runs require background access too).
`trigger` is `periodic`, `unlock` or `manual`.

## Lines, config and events

- `lines` in a reply (not null) replace the tidbit set: each line goes through
  `TidbitRules.accept` as a hub line (up to 36 hours ahead; an already-expired line is dropped)
  into `TidbitsStore.replace` (up to sixteen stored; at most three drawn in all, a quote in its
  own place among the three).
  New kinds `routine`, `gym`, `health`; actions `open_page:<home|sessions|day|gym|notebook>` and
  `check:<id>`; `talk` is dropped with a note for now; `starts_at` waits, `place` draws only while
  the current place matches. `check:` on tap marks the line tapped and queues `routine_check` for
  today in the hub's time zone. `hub_config.json` keeps the last readable config. Its `pages.order` orders available pages.
- **Settings › Routine** defaults on. The phone schedules from the saved plan offline, using one
  alarm for the next reminder or local midnight. Only the Routine channel posts. Allow notifications
  to see nudges and exact times for punctual delivery. Done and `check:` update the same local ticks.
  After four hours away, a foreground counts as wake only from 90 minutes before the configured
  wake window through three hours after it. An in-band Health Connect sleep end takes priority,
  even if read later. The phone keeps 60 local days of ticks and wakes.
- A connected hub (e.g. `https://hub.example`) can change Opagent's settings and layout through
  the same allowlist as the phone tools. Changes appear under **Changed by an agent** with a Hub
  label and Undo. `hub_receipts.json` records IDs before execution, never payloads. The next sync
  reports done or failed; an interrupted command counts as failed rather than running twice.
  Disconnect retains receipts for replay protection. Expired items, `notify` and unknown kinds
  get no acknowledgement.
- Events: `line_state` (`shown` once per line id, reported by the visible home renderer — the rows
  actually drawn within its font-scale limit and the quote slot, keyed on the rendered line's id,
  on the home page while Opagent is in front; lines received in Settings, on another page or while
  locked wait until drawn, and a cold start before Prefs load replays what was drawn — and
  `tapped`/`dismissed`), `wake` and `routine_check`, file-backed in
  `hub_events.json` (≤ 500, oldest non-Gym event dropped; if all 500 are workout events,
  Gym asks for a sync before accepting another). Up to 200 go with the next sync and are removed only
  after a 200.

## What never leaves the phone

No session content, no notification or message text, no keys, and no hub address or token outside
the Authorization header to that address. Telemetry (`hub.sync`) carries only the trigger, the
result name, HTTP status codes and counts.

Not seen on a device until a release; no tests or emulator by repo rule.
